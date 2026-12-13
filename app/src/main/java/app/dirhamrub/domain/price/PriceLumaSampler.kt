package app.dirhamrub.domain.price

import java.nio.ByteBuffer

/** Уменьшение Y-плоскости с усреднением, чтобы при движении не исчезали тонкие штрихи. */
internal class PriceLumaSampler {
    private var first = ByteArray(0)
    private var second = ByteArray(0)

    fun sample(
        plane: ByteBuffer, rowStride: Int, pixelStride: Int, step: Int, output: PriceLuma,
    ) {
        val data = plane.duplicate()
        val origin = data.position()
        val span = separation(step)
        val stride = step * pixelStride
        val offset = span * pixelStride
        val length = (output.width - 1) * stride + offset + 1
        if (first.size < length) {
            first = ByteArray(length)
            second = ByteArray(length)
        }
        for (y in 0 until output.height) {
            val row = origin + y * step * rowStride
            val start = y * output.width
            data.position(row)
            if (step == 1 && pixelStride == 1) {
                data.get(output.bytes, start, output.width)
                continue
            }
            data.get(first, 0, length)
            data.position(row + span * rowStride)
            data.get(second, 0, length)
            for (x in 0 until output.width) {
                val i = x * stride
                val sum = (first[i].toInt() and 255) + (first[i + offset].toInt() and 255) +
                    (second[i].toInt() and 255) + (second[i + offset].toInt() and 255)
                output.bytes[start + x] = ((sum + 2) / 4).toByte()
            }
        }
    }

    fun centerOffset(step: Int): Float = separation(step) * 0.5f

    private fun separation(step: Int) = if (step == 1) 0 else (step + 1) / 2
}
