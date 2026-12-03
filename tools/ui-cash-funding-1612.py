"""Verify cash drafts or run the targeted interface checks for this release."""
import re
import subprocess
import sys
import time
from pathlib import Path
from tempfile import TemporaryDirectory

from ui_tree import read_tree

PACKAGE = "ru.kurspocheku"


def adb(*args):
    if args[:3] == ("shell", "uiautomator", "dump"):
        args = ("shell", "timeout", "12", *args[1:])
    return subprocess.check_output(["adb", *args], text=True, timeout=35)


def start(screen, *extras, seed=True):
    adb("shell", "am", "force-stop", PACKAGE)
    demo = ["--ez", "demo", "true"] if seed else []
    print(adb(
        "shell", "am", "start", "-W", "-n", f"{PACKAGE}/app.dirhamrub.MainActivity",
        "--es", "screen", screen, *demo, *extras,
    ), flush=True)


def bounds(node):
    return tuple(map(int, re.findall(r"\d+", node.get("bounds", ""))))


def labels(node):
    return tuple(re.sub(r"\s+", " ", node.get(key, "")) for key in ("text", "content-desc"))


def nodes():
    root = read_tree(adb, "/sdcard/kpc-cash-funding-1612.xml")
    return [node for node in root.iter("node") if node.get("package") == PACKAGE]


def scroll_down(current):
    for node in current:
        if node.get("scrollable") != "true" and node.get("class") != "android.widget.ScrollView":
            continue
        left, top, right, bottom = bounds(node)
        if bottom - top > 240:
            x = str((left + right) // 2)
            end = top + (bottom - top) // 3
            adb("shell", "input", "swipe", x, str(bottom - 45), x, str(end), "580")
            return


def find(label, *, prefix=False, scroll=False, selected=False):
    for _ in range(7):
        current = nodes()
        for node in current:
            if selected and "true" not in (node.get("checked"), node.get("selected")):
                continue
            # Compose can expose the text as a child of the selectable control.
            names = (value for child in node.iter("node") for value in labels(child)) if selected else labels(node)
            if any(value.startswith(label) if prefix else value == label for value in names):
                left, top, right, bottom = bounds(node)
                if left < right and top < bottom:
                    return node
        if scroll:
            scroll_down(current)
    raise AssertionError(f"{label!r} missing. Visible labels: {[pair for node in current if any(pair := labels(node))]}")


def tap(label, *, scroll=False, prefix=False):
    left, top, right, bottom = bounds(find(label, scroll=scroll, prefix=prefix))
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))
    time.sleep(0.75)


def capture(path):
    data = subprocess.check_output(["adb", "exec-out", "screencap", "-p"], timeout=20)
    assert data.startswith(b"\x89PNG\r\n\x1a\n"), f"Invalid screencap: {path}"
    path.write_bytes(data)


def center(node):
    left, top, right, bottom = bounds(node)
    return str((left + right) // 2), str((top + bottom) // 2)


def field(label, expected=None):
    for _ in range(6):
        current = nodes()
        for node in current:
            if node.get("class") != "android.widget.EditText":
                continue
            if not any(label in labels(child) for child in node.iter("node")):
                continue
            left, top, right, bottom = bounds(node)
            if right <= left or bottom <= top:
                continue
            value = re.sub(r"\s+", "", node.get("text", ""))
            if expected is None:
                return node
            assert value == expected, f"{label}: expected {expected!r}, got {value!r}"
            return node
        scroll_down(current)
    raise AssertionError(f"Missing editable field {label!r}")


def enter(label, digits):
    x, y = center(field(label, ""))
    adb("shell", "input", "tap", x, y)
    adb("shell", "input", "text", digits)
    if "mInputShown=true" in adb("shell", "dumpsys", "input_method"):
        adb("shell", "input", "keyevent", "KEYCODE_BACK")
    field(label, digits)


def exchange_saved():
    find("Обменник", selected=True, scroll=True)
    field("Отдал", "100")
    field("Получил", "15000")
    find("USD ▾")


def atm_empty():
    find("Банкомат", selected=True, scroll=True)
    field("Сняли", "")
    field("Списали с карты", "")
    assert not any(value.startswith("✓ По этому чеку") for node in nodes() for value in labels(node))


def atm_saved():
    find("Банкомат", selected=True, scroll=True)
    field("Сняли", "12000")
    field("Списали с карты", "8000")


def open_saved_cash(label):
    start("money", seed=False)
    tap(label)
    find("Наличные")


def record_preview_tabs():
    cash_switch = find("Обменник", selected=True)
    atm_switch = find("Банкомат")
    remote = "/sdcard/cash-funding-1612.mp4"
    adb("shell", "rm", "-f", remote)
    recorder = subprocess.Popen(
        ["adb", "shell", "screenrecord", "--size", "540x1200", "--bit-rate", "2000000", "--time-limit", "4", remote],
        stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
    )
    try:
        time.sleep(0.8)
        adb("shell", "input", "tap", *center(atm_switch))
        time.sleep(1.1)
        adb("shell", "input", "tap", *center(cash_switch))
    finally:
        _, errors = recorder.communicate(timeout=13)
        assert recorder.returncode == 0, errors.decode(errors="replace")
    adb("pull", remote, str(out / "cash-funding-1612.mp4"))


out = Path("screens")
def verify_funding():
    adb("shell", "settings", "put", "global", "animator_duration_scale", "1")
    adb("shell", "cmd", "uimode", "night", "yes")
    start("money", "--es", "spend", "JPY")
    tap("Добавить наличные")
    find("Новые наличные")
    find("Валюта наличных")
    tap("RUB ▾", scroll=True)
    tap("🇺🇸 USD ·", prefix=True)
    find("USD ▾")
    enter("Отдал", "100")
    enter("Получил", "15000")

    # Re-tapping the current source used to replace the selected USD with the home currency.
    tap("Обменник", scroll=True)
    exchange_saved()
    tap("Сохранить")
    find("Наличные JPY")
    open_saved_cash("Наличные JPY")
    exchange_saved()
    tap("Банкомат")
    atm_empty()
    print("USD 100 → JPY 15000 kept USD after reopening; ATM stayed empty.", flush=True)
    enter("Сняли", "12000")
    enter("Списали с карты", "8000")
    tap("Обменник", scroll=True)
    exchange_saved()
    tap("Банкомат")
    field("Сняли", "12000")
    field("Списали с карты", "8000")
    tap("Обменник", scroll=True)
    tap("Сохранить")
    find("Наличные JPY")
    open_saved_cash("Наличные JPY")
    exchange_saved()

    with TemporaryDirectory() as temp:
        exchange_png = Path(temp) / "exchange.png"
        atm_png = Path(temp) / "atm.png"
        capture(exchange_png)
        record_preview_tabs()
        exchange_saved()
        tap("Банкомат")
        atm_saved()
        capture(atm_png)
        subprocess.run(
            ["ffmpeg", "-v", "error", "-y", "-i", str(exchange_png), "-i", str(atm_png),
             "-filter_complex", "hstack=inputs=2", "-frames:v", "1", "-threads", "1", "-update", "1",
             str(out / "cash-funding-1612.png")],
            check=True, timeout=25,
        )

    # Saving from the ATM tab keeps both explicitly entered receipts.
    tap("Сохранить")
    find("Наличные JPY")
    open_saved_cash("Наличные JPY")
    exchange_saved()
    tap("Банкомат")
    atm_saved()
    print("Both entered exchange and ATM receipts remained independent after save and reopen.", flush=True)

    # Existing ATM receipts must keep the inverse separation, including after saving the empty exchange tab.
    open_saved_cash("Наличные THB")
    find("Банкомат", selected=True, scroll=True)
    field("Сняли", "10000")
    field("Списали с карты", "2210")
    tap("Обменник")
    field("Отдал", "")
    field("Получил", "")
    tap("Сохранить")
    find("Наличные THB")
    open_saved_cash("Наличные THB")
    find("Банкомат", selected=True, scroll=True)
    field("Сняли", "10000")
    field("Списали с карты", "2210")
    print("Saved ATM withdrawal stayed separate and survived saving from the empty exchange tab.", flush=True)


    # Exercise the short-window layout with Android's larger text setting.
    old_font_scale = adb("shell", "settings", "get", "system", "font_scale").strip()
    try:
        adb("shell", "wm", "size", "720x960")
        adb("shell", "settings", "put", "system", "font_scale", "1.4")
        start("main")
        price_field = find("Цена на ценнике", prefix=True)
        capture(out / "calculator-compact-16110.png")
        _, top, _, bottom = bounds(price_field)
        assert bottom - top >= 104, "The amount in the price field is clipped"
        find("7")
        find("0")
        scroll_down(nodes())
        find("7")
        print("Price and keypad remained visible in a short window with 1.4× text; the body can scroll.", flush=True)
    finally:
        adb("shell", "wm", "size", "720x1600")
        if old_font_scale == "null":
            adb("shell", "settings", "delete", "system", "font_scale")
        else:
            adb("shell", "settings", "put", "system", "font_scale", old_font_scale)


    # Persist the setting at tap time even if the user leaves before the indicator settles.
    start("settings", seed=False)
    x, y = center(find("Без анимаций", scroll=True))
    adb("shell", f"input tap {x} {y} && input keyevent KEYCODE_BACK")
    find("7")
    start("settings", seed=False)
    find("Без анимаций", scroll=True, selected=True)
    print("Motion preference survived immediate Back and a fresh start.", flush=True)


def verify_interface():
    adb("shell", "settings", "put", "global", "animator_duration_scale", "1")
    adb("shell", "cmd", "uimode", "night", "yes")
    start("money", "--es", "spend", "JPY")
    tap("Добавить наличные")
    find("Новые наличные")
    find("Обменник", selected=True, scroll=True)
    capture(out / "cash-controls-16113.png")
    record_preview_tabs()
    tap("Банкомат")
    find("Банкомат", selected=True)
    find("Обычно не нужно — считаем по обмену", scroll=True)

    old_font_scale = adb("shell", "settings", "get", "system", "font_scale").strip()
    try:
        adb("shell", "wm", "density", "360")
        adb("shell", "settings", "put", "system", "font_scale", "1.5")
        start("editor", "--es", "card", "demo-cny")
        find("UnionPay из РФ", selected=True, scroll=True)
        find("Зарубежная UnionPay")
        capture(out / "editor-network-16113.png")
    finally:
        adb("shell", "wm", "density", "288")
        if old_font_scale == "null":
            adb("shell", "settings", "delete", "system", "font_scale")
        else:
            adb("shell", "settings", "put", "system", "font_scale", old_font_scale)

    start("card-style")
    tap("Карта для оформления")
    tap("Карта в юанях")
    find("UnionPay из РФ")
    find("Голограмма", scroll=True)
    capture(out / "card-material-16113.png")

    start("settings", seed=False)
    find("В роуминге не тратим мобильный трафик:", prefix=True, scroll=True)
    print("Cash labels, UnionPay names, material choice, and Wi-Fi explanation found.", flush=True)


def verify_wallet_editor():
    adb("shell", "settings", "put", "global", "animator_duration_scale", "1")
    adb("shell", "cmd", "uimode", "night", "yes")
    card_name = "Карта в юанях"

    start("card-style", "--ez", "receiptDemo", "true")
    tap("Карта для оформления")
    tap(card_name)
    tap("Голограмма", scroll=True)
    find("Голограмма", selected=True)
    capture(out / "hologram-style.png")
    tap("Применить")
    time.sleep(1.5)

    start("money", seed=False)
    find(card_name, scroll=True)
    capture(out / "hologram-wallet.png")
    tap(card_name)
    find("Карта")
    capture(out / "hologram-editor.png")
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    row = find(card_name)
    find("Карты и наличные")

    # Slow the recording down to make intermediate frames visible on the CI emulator.
    adb("shell", "settings", "put", "global", "animator_duration_scale", "3")
    remote = "/sdcard/wallet-editor.mp4"
    adb("shell", "rm", "-f", remote)
    recorder = subprocess.Popen(
        ["adb", "shell", "screenrecord", "--size", "540x1200", "--bit-rate", "2000000", "--time-limit", "16", remote],
        stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
    )
    try:
        time.sleep(0.8)
        adb("shell", "input", "tap", *center(row))
        find("Карта")
        adb("shell", "input", "keyevent", "KEYCODE_BACK")
        find("Карты и наличные")
        find(card_name)
    finally:
        _, errors = recorder.communicate(timeout=20)
        adb("shell", "settings", "put", "global", "animator_duration_scale", "1")
        assert recorder.returncode == 0, errors.decode(errors="replace")
    adb("pull", remote, str(out / "wallet-editor.mp4"))

    start("settings", seed=False)
    tap("Без анимаций", scroll=True)
    find("Без анимаций", selected=True)
    start("money", seed=False)
    tap(card_name)
    find("Карта")
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    find("Карты и наличные")
    find(card_name)
    print("Wallet editor opened and returned with animations on and off.", flush=True)


if "--wallet-editor" in sys.argv:
    verify_wallet_editor()
elif "--polish" in sys.argv:
    verify_interface()
else:
    verify_funding()
