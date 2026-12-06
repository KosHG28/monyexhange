package app.dirhamrub.data

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.AtomicFile
import app.dirhamrub.domain.wallet.BankCard
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * Pro: копия скриншота банка при чеке — чтобы потом видеть, откуда взялись суммы. Хранится только на телефоне,
 * в папке приложения (в резервные копии не попадает), уменьшенной до 1600 px по длинной стороне.
 * Файл — «<id карты>-<вид чека>.jpg»: на каждый вид чека карты — последний скриншот.
 */
data class ReceiptFile(val file: File, val revision: Long)

data class ReceiptAttachment(val uri: Uri, val receiptId: String?)

object ReceiptShots {
    private const val MAX_SIDE = 1600
    private val writes = Mutex()

    private fun dir(context: Context): File = File(context.noBackupFilesDir, "receipt-shots").apply { mkdirs() }

    /** Вид чека для имени файла: покупка в валюте [spend] или пополнение. */
    fun purchaseKind(spendCode: String): String = "buy-$spendCode"
    const val TRANSFER_KIND = "topup"

    internal fun legacyId(cardId: String, kind: String, index: Int): String =
        UUID.nameUUIDFromBytes("$cardId/$kind/$index".toByteArray()).toString()

    private fun receiptId(card: BankCard, kind: String, legacy: Boolean = false): String? {
        if (kind == TRANSFER_KIND) {
            val receipt = card.transfer ?: return null
            return receipt.receiptId ?: if (legacy) legacyId(card.id, kind, 0) else null
        }
        val currency = app.dirhamrub.domain.wallet.Currency.byCode(kind.removePrefix("buy-")) ?: return null
        val receipt = card.purchaseFor(currency) ?: return null
        return receipt.receiptId ?: if (legacy) legacyId(card.id, "purchase", card.purchases.lastIndexOf(receipt)) else null
    }

    fun file(context: Context, cardId: String, kind: String): File = File(dir(context), "${safe(cardId)}-$kind.jpg")

    /** Все сохранённые скриншоты карты, новые первыми. */
    fun list(context: Context, cardId: String): List<File> =
        dir(context).listFiles { f -> f.name.startsWith("${safe(cardId)}-") }?.sortedByDescending { it.lastModified() }.orEmpty()

    /** File metadata is acquired off-main, not during composition of image thumbnails. */
    suspend fun entries(context: Context, card: BankCard, kinds: Set<String>): List<ReceiptFile> = withContext(Dispatchers.IO) {
        kinds.flatMap { kind ->
            val bound = receiptIds(card, kind).map { stableFile(context, card, kind, it) }.filter(File::isFile)
            (bound + listOfNotNull(existingFile(context, card, kind))).distinct().map { ReceiptFile(it, it.lastModified()) }
        }.sortedByDescending { it.revision }
    }

    private fun receiptIds(card: BankCard, kind: String): Set<String> =
        if (kind == TRANSFER_KIND) (listOfNotNull(card.transfer) + card.history).mapNotNull { it.receiptId }.toSet()
        else card.purchases.filter { purchaseKind(it.spend.code) == kind }.mapNotNull { it.receiptId }.toSet()

    private fun stableFile(context: Context, card: BankCard, kind: String, receiptId: String): File =
        file(context, card.id, "$kind-${safe(receiptId)}")

    private fun existingFile(context: Context, card: BankCard, kind: String): File? =
        identifiedFile(context, card, kind)?.takeIf(File::isFile)
            ?: identifiedFile(context, card, kind, useId = false)?.takeIf(File::isFile)
            ?: file(context, card.id, kind).takeIf(File::isFile)

    private fun identifiedFile(context: Context, card: BankCard, kind: String, useId: Boolean = true): File? {
        if (useId) receiptId(card, kind)?.let { return stableFile(context, card, kind, it) }
        val identity = if (kind == TRANSFER_KIND) {
            val receipt = card.transfer ?: return null
            listOf(card.currency.code, receipt.sentCurrency.code, receipt.date.toString(),
                receipt.sent.stripTrailingZeros().toPlainString(), receipt.got.stripTrailingZeros().toPlainString())
        } else {
            val currency = app.dirhamrub.domain.wallet.Currency.byCode(kind.removePrefix("buy-")) ?: return null
            val receipt = card.purchaseFor(currency) ?: return null
            listOf(card.currency.code, receipt.spend.code, receipt.date.toString(),
                receipt.paid.stripTrailingZeros().toPlainString(), receipt.price.stripTrailingZeros().toPlainString())
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(identity.joinToString("|").toByteArray())
            .take(16).joinToString("") { "%02x".format(it) }
        return file(context, card.id, "$kind-$digest")
    }

    private fun draftDir(context: Context) = File(context.noBackupFilesDir, "receipt-drafts").apply { mkdirs() }

    /** Prepare one bounded copy of the OCR bitmap for preview and durable draft attachment. */
    internal fun stage(context: Context, source: Bitmap): Uri? = runCatching {
        val dir = draftDir(context)
        val file = File(dir, "${UUID.randomUUID()}.jpg")
        val dimensions = boundedImageSize(source.width, source.height, MAX_SIDE)
        val scaled = if (dimensions.width == source.width && dimensions.height == source.height) source
        else Bitmap.createScaledBitmap(source, dimensions.width, dimensions.height, true)
        try {
            file.outputStream().use { check(scaled.compress(Bitmap.CompressFormat.JPEG, 82, it)) }
            Uri.fromFile(file)
        } catch (error: Exception) {
            file.delete()
            throw error
        } finally {
            if (scaled !== source) scaled.recycle()
        }
    }.getOrNull()

    suspend fun prepare(
        context: Context,
        card: BankCard,
        images: Map<String, ReceiptAttachment>,
        previous: BankCard? = null,
        changedKinds: Set<String> = emptySet(),
    ): Boolean = writes.withLock {
        withContext(Dispatchers.IO) {
            val moved = changedKinds.all { kind ->
                val old = previous ?: return@all true
                val id = receiptId(old, kind, legacy = true)?.takeIf { it in receiptIds(card, kind) } ?: return@all true
                if (images[kind]?.receiptId == id) return@all true
                val source = existingFile(context, old, kind) ?: return@all true
                val target = stableFile(context, card, kind, id)
                source == target || writeDraft(source, target)
            }
            moved && images.all { (kind, attachment) ->
                val uri = attachment.uri
                val source = uri.path?.let(::File)?.takeIf { uri.scheme == "file" && it.parentFile == draftDir(context) }
                val target = attachment.receiptId?.let { stableFile(context, card, kind, it) }
                    ?: identifiedFile(context, card, kind)
                if (source == null || target == null) false else writeDraft(source, target)
            }
        }
    }

    private fun writeDraft(source: File, target: File): Boolean {
        val atomic = AtomicFile(target)
        return runCatching {
            val output = atomic.startWrite()
            try {
                source.inputStream().use { it.copyTo(output) }
                atomic.finishWrite(output)
            } catch (error: Exception) {
                atomic.failWrite(output)
                throw error
            }
        }.isSuccess
    }

    suspend fun prune(context: Context, card: BankCard, kinds: Set<String>) = writes.withLock {
        withContext(Dispatchers.IO) {
            val files = list(context, card.id)
            for (kind in kinds) {
                val keep = receiptIds(card, kind).mapTo(HashSet()) { stableFile(context, card, kind, it) }
                identifiedFile(context, card, kind)?.let { keep += it }
                val legacy = file(context, card.id, kind)
                files.filter { it !in keep && (it == legacy || it.name.startsWith(legacy.nameWithoutExtension + "-")) }
                    .forEach { AtomicFile(it).delete() }
            }
        }
    }

    /** Карту удалили — её скриншоты тоже. */
    suspend fun deleteCard(context: Context, cardId: String) = writes.withLock {
        withContext(Dispatchers.IO) {
            list(context, cardId).forEach { AtomicFile(it).delete() }
        }
    }

    /** Скриншоты карт, которых больше нет (удалили, или новую карту не сохранили). */
    suspend fun cleanup(context: Context, cardIds: Set<String>, olderThanMillis: Long = System.currentTimeMillis()) = writes.withLock {
        val keep = cardIds.map(::safe).toSet()
        val expired = olderThanMillis - 7 * 24 * 60 * 60 * 1_000L
        draftDir(context).listFiles()?.forEach { if (it.lastModified() < expired) it.delete() }
        dir(context).listFiles()?.forEach { f ->
            if (f.lastModified() < olderThanMillis && keep.none { f.name.startsWith("$it-") }) f.delete()
        }
    }

    private fun safe(id: String): String = id.replace(Regex("[^A-Za-z0-9_]"), "_")
}
