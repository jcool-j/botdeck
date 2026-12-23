"""Reproduce the Telegram Android UI resources used in BotDeck. Run from repository root."""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.request import urlopen
from hashlib import sha256
import subprocess
import time

COMMIT = "4a0740dc2a41e53bbb563eee9dafdcf3999bb8d7"
URL = f"https://raw.githubusercontent.com/TelegramMessenger/Telegram-Android/{COMMIT}/TMessagesProj/src/main/res/"
DOC = Path("docs/telegram")
RES = Path("app/src/main/res")
files = {
    "drawable": "send_plane_24.xml filled_fab_compose_32.xml ic_ab_close.xml outline_header_search.xml menu_reply.xml outline_profile_settings.xml outline_add_account.xml menu_topic_add.xml settings_chat.xml settings_privacy.xml settings_data.xml settings_account.xml",
    "drawable-xxhdpi": "msg_input_attach2.webp ic_ab_other.webp ic_ab_done.webp msg_bot.webp msg_gallery.webp msg_photos.webp msg_copy.webp msg_delete.png msg_download.webp msg_edit.webp msg_forward.webp msg_pin.webp msg_add.webp",
    "raw": "default_pattern.svg",
}

def fetch(name):
    folder, filename = name.split("/")
    path = DOC / filename if folder == "raw" else RES / folder / ("tg_" + filename)
    path.parent.mkdir(parents=True, exist_ok=True)
    for attempt in range(3):
        try:
            with urlopen(URL + name, timeout=30) as response:
                data = response.read()
            break
        except OSError:
            if attempt == 2:
                raise
            time.sleep(2)
    path.write_bytes(data)
    return f"{sha256(data).hexdigest()}  {name}\n"

with ThreadPoolExecutor(4) as pool:
    manifest = list(pool.map(fetch, [f"{k}/{f}" for k, values in files.items() for f in values.split()]))
(DOC / "SHA256SUMS").write_text("".join(manifest))
mask = RES / "drawable-nodpi/tg_pattern.png"
mask.parent.mkdir(parents=True, exist_ok=True)
subprocess.run(["inkscape", str(DOC / "default_pattern.svg"), "--export-width=900", "--export-filename=" + str(mask)], check=True)
