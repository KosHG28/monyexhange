"""Review the editor transition, wallet, calculator and rate sources on Android."""
import re
import subprocess
import sys
import time
from datetime import date, timedelta
from pathlib import Path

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
    root = read_tree(adb, "/sdcard/kpc-editor-161.xml")
    return [node for node in root.iter("node") if node.get("package") == PACKAGE]


def scroll_down(current):
    for node in current:
        if node.get("class") != "android.widget.ScrollView":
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


def record_kind_transition(card, cash):
    name = "editor-switch-161.mp4"
    remote = f"/sdcard/{name}"
    adb("shell", "rm", "-f", remote)
    process = subprocess.Popen(
        ["adb", "shell", "screenrecord", "--size", "540x1200", "--bit-rate", "2000000", "--time-limit", "5", remote],
        stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
    )
    try:
        time.sleep(0.8)
        adb("shell", "input", "tap", *center(cash))
        time.sleep(1.2)
        adb("shell", "input", "tap", *center(card))
    finally:
        _, errors = process.communicate(timeout=13)
        assert process.returncode == 0, errors.decode(errors="replace")
    adb("pull", remote, str(out / name))
    assert (out / name).stat().st_size > 1000, "Preview transition recording is empty"


def no_text(label):
    assert all(label not in labels(node) for node in nodes()), label


out = Path("screens")
empty_hint = "Добавьте карту или наличные — посчитаем по их курсу. Пока — по курсу ЦБ"


def check_rate_row(prefix):
    rate = find(prefix, prefix=True)
    keypad = find("7")
    assert bounds(rate)[3] < bounds(keypad)[1], "The rate row must sit above the keypad"
    current = nodes()
    assert not any("за неделю" in label for node in current for label in labels(node))
    assert not any("Добавить карту или наличные" in labels(node) for node in current)
    return rate


def check_payment_spacing(first_row, input_label="Цена на ценнике:"):
    price = find(input_label, prefix=True)
    gap = bounds(first_row)[1] - bounds(price)[3]
    _, keypad_top, _, keypad_bottom = bounds(find("7"))
    assert 0 <= gap < keypad_bottom - keypad_top, f"Unexpected gap after the amount field: {gap}px"


def verify_rate_row():
    adb("shell", "settings", "put", "global", "animator_duration_scale", "0")
    adb("shell", "cmd", "uimode", "night", "no")
    start("main", "--es", "spend", "JPY", "--ez", "nocards", "true")
    hint = find(empty_hint)
    check_payment_spacing(hint)
    rate = check_rate_row("100 JPY = ")
    assert bounds(hint)[3] < bounds(rate)[1]
    capture(out / "rate-row-empty.png")

    tap(empty_hint)
    find("Новая карта")
    find("Карта", selected=True)
    tap("Наличные")
    find("Новые наличные")
    find("Наличные", selected=True)
    tap("Карта")
    tap("Сохранить")
    find("Карта ", prefix=True)
    tap("Итог:", prefix=True)
    tap("Очистить")
    tap("7")
    tap("8")
    tap("Стереть.", prefix=True)
    find("Сколько у вас: 7 RUB")
    x, y = center(find("Стереть.", prefix=True))
    adb("shell", "input", "swipe", x, y, x, y, "750")
    check_payment_spacing(find("Карта ", prefix=True), input_label="Сколько у вас: 0 RUB")
    check_rate_row("100 JPY = ")
    no_text(empty_hint)
    capture(out / "rate-row-one-card.png")

    adb("shell", "cmd", "uimode", "night", "yes")
    start("main")
    check_payment_spacing(find("Наличные AED", prefix=True))
    find("Карта в тенге", prefix=True)
    find("Карта в юанях", prefix=True)
    check_rate_row("1 AED = ")
    no_text(empty_hint)
    capture(out / "rate-row-filled.png")

    start("pro", "--ez", "receiptDemo", "true", seed=False)
    find("AMOLED", scroll=True)
    switch = next(
        node for node in nodes()
        if node.get("checkable") == "true" and any("AMOLED" in labels(child) for child in node.iter("node"))
    )
    adb("shell", "input", "tap", *center(switch))
    find("AMOLED", selected=True)
    start("main", seed=False)
    check_rate_row("1 AED = ")
    capture(out / "keypad-amoled.png")

    previous_font_scale = adb("shell", "settings", "get", "system", "font_scale").strip()
    try:
        adb("shell", "wm", "size", "720x960")
        adb("shell", "settings", "put", "system", "font_scale", "1.4")
        start("main", seed=False)
        find("Цена на ценнике:", prefix=True)
        find("7")
        find("0")
    finally:
        adb("shell", "wm", "size", "720x1600")
        if previous_font_scale == "null":
            adb("shell", "settings", "delete", "system", "font_scale")
        else:
            adb("shell", "settings", "put", "system", "font_scale", previous_font_scale)
    print("Payment spacing, keypad actions, AMOLED and a short window with 1.4× text verified.", flush=True)


def verify_purchase_alert():
    adb("shell", "cmd", "uimode", "night", "no")
    adb("shell", "settings", "put", "global", "animator_duration_scale", "1")
    start("main", "--ez", "purchaseAlertDemo", "true")
    warning = "Курс изменился для 2 карт"
    find(warning)
    find("Карта в тенге")
    find("Карта в юанях")
    capture(out / "purchase-alert.png")
    tap("Позже")
    no_text("Позже")
    tap(warning)
    find("Позже")
    purchase_row = center(find("Карта в юанях"))
    remote = "/sdcard/purchase-alert-editor.mp4"
    adb("shell", "rm", "-f", remote)
    recording = subprocess.Popen(
        ["adb", "shell", "screenrecord", "--size", "540x1200", "--time-limit", "5", remote],
        stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
    )
    try:
        time.sleep(0.8)
        adb("shell", "input", "tap", *purchase_row)
    finally:
        _, errors = recording.communicate(timeout=13)
        assert recording.returncode == 0, errors.decode(errors="replace")
    video = out / "purchase-alert-editor.mp4"
    adb("pull", remote, str(video))
    assert video.stat().st_size > 1000
    find("Списали")
    today = date.fromisoformat(adb("shell", "date", "+%F").strip())
    months = ("января", "февраля", "марта", "апреля", "мая", "июня",
              "июля", "августа", "сентября", "октября", "ноября", "декабря")
    tap(f"Дата покупки: {today.day} {months[today.month - 1]}")
    find("Дата покупки")
    tap("Вчера")
    yesterday = today - timedelta(days=1)
    find(yesterday.isoformat())
    capture(out / "purchase-date.png")
    tap("Сохранить")
    find(f"Дата покупки: {yesterday.day} {months[yesterday.month - 1]}")
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    find(warning)
    no_text("Позже")
    print("Grouped alerts, reopening the sheet, the targeted new receipt and editing its date verified.", flush=True)


def verify_payment_flights():
    adb("shell", "cmd", "uimode", "night", "no")
    adb("shell", "settings", "put", "global", "animator_duration_scale", "3")
    remote = "/sdcard/calculator-payment-flight.mp4"
    adb("shell", "rm", "-f", remote)
    recording = None
    try:
        start("main")
        for label, field in (
            ("Карта в юанях", "Валюта карты"),
            ("Наличные AED", "Валюта наличных"),
        ):
            row = find(label, prefix=True)
            if "true" not in (row.get("selected"), row.get("checked")):
                tap(label, prefix=True)
            before = bounds(find(label, prefix=True, selected=True))
            if recording is None:
                recording = subprocess.Popen(
                    ["adb", "shell", "screenrecord", "--size", "540x1200", "--time-limit", "8", remote],
                    stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
                )
                time.sleep(0.8)
            tap(label, prefix=True)
            find(field)
            adb("shell", "input", "keyevent", "KEYCODE_BACK")
            after = bounds(find(label, prefix=True, selected=True))
            assert before == after, f"{label} changed position after returning from the editor"
        print("Card and cash open their editors from the calculator and return to the same rows.", flush=True)
    finally:
        if recording is not None:
            _, errors = recording.communicate(timeout=13)
            assert recording.returncode == 0, errors.decode(errors="replace")
            video = out / "calculator-payment-flight.mp4"
            adb("pull", remote, str(video))
            assert video.stat().st_size > 1000
        adb("shell", "settings", "put", "global", "animator_duration_scale", "1")


if "--payment-flights" in sys.argv:
    verify_payment_flights()
    sys.exit(0)


if "--purchase-alert" in sys.argv:
    verify_purchase_alert()
    sys.exit(0)


if "--rate-row" in sys.argv:
    try:
        verify_rate_row()
    finally:
        adb("shell", "settings", "put", "global", "animator_duration_scale", "1")
    sys.exit(0)


adb("shell", "settings", "put", "global", "animator_duration_scale", "1")
adb("shell", "cmd", "uimode", "night", "yes")
start("main")
find("Наличные AED", prefix=True)
find("Итог:", prefix=True)
check_rate_row("1 AED = ")
capture(out / "calculator-161.png")

start("main", "--ez", "nocards", "true")
tap(empty_hint)
find("Новая карта")
card = find("Карта")
cash = find("Наличные")
record_kind_transition(card, cash)
find("Новая карта")
tap("Наличные")
find("Новые наличные")
find("Наличные", selected=True)
assert abs(bounds(find("Карта"))[1] - bounds(card)[1]) <= 1, "Switching carrier changed the height of the preview"
tap("Банкомат", scroll=True)
find("Банкомат", selected=True)
find("Сняли", scroll=True)
find("Списали с карты")
no_text("Снятие в банкомате")
capture(out / "cash-atm-161.png")
print("Both new-carrier titles, fixed preview geometry and the ATM form verified.", flush=True)

start("editor", "--es", "card", "demo-cny")
find("Карта")
find("UnionPay из РФ")
find("КУРС КАРТЫ", scroll=True)
no_text("Валюта расчёта UnionPay")
start("editor", "--es", "card", "demo-aed-cash", seed=False)
find("Наличные")
no_text("Новые наличные")

start("money", seed=False)
find("Карта в тенге")
find("Наличные AED")
find("Наличные THB")
capture(out / "wallet-161.png")

adb("shell", "cmd", "uimode", "night", "no")
start("settings", seed=False)
sources = ("ЦБ РФ", "UnionPay", "Неделю назад", "На даты чеков")
positions = [bounds(find(label, scroll=True))[1] for label in sources]
assert positions == sorted(set(positions)), f"Incorrect source order: {positions}"
find("Чек")
find("Карты UnionPay и валюты без ЦБ")
no_text("Загружено:")
capture(out / "rate-sources-161.png")
tap("Без анимаций", scroll=True)
find("Без анимаций", selected=True)
start("editor", "--es", "card", "new", seed=False)
tap("Наличные")
find("Новые наличные")
print("Rate source order, enabled UnionPay and carrier switching in reduced-motion mode verified.", flush=True)

start("main", "--ez", "nocards", "true")
tap(empty_hint)
find("Новая карта")
print("The empty wallet hint opens the editor.", flush=True)
