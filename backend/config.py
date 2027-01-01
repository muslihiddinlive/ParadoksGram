import os

# Telegram API credentials (my.telegram.org dan olinadi)
API_ID = int(os.environ["TG_API_ID"])
API_HASH = os.environ["TG_API_HASH"]

# TG_API_ID doim 32-bitli butun son bo'lishi kerak (my.telegram.org'dagi "App api_id").
# Agar bu qiymat noto'g'ri joylashtirilgan bo'lsa (masalan API_HASH bilan aralashtirilsa
# yoki ortiqcha raqam qo'shilib ketsa), Telethon buni struct.error sifatida juda
# tushunarsiz chiqaradi ("'i' format requires ..."). Shu yerda darhol aniq xato beramiz.
if not (-2147483648 <= API_ID <= 2147483647):
    raise RuntimeError(
        "TG_API_ID noto'g'ri: qiymati 32-bitli butun son chegarasidan tashqarida "
        f"({API_ID}). Render muhit o'zgaruvchilarida TG_API_ID ni my.telegram.org'dagi "
        "'App api_id' qiymati bilan almashtiring (faqat raqamlar, API_HASH emas)."
    )

# Sessiya satrlarini shifrlash uchun kalit.
# Generatsiya qilish: python -c "from cryptography.fernet import Fernet; print(Fernet.generate_key().decode())"
ENCRYPT_KEY = os.environ["SESSION_ENCRYPT_KEY"]

# Render "PORT" muhit o'zgaruvchisini o'zi beradi
PORT = int(os.environ.get("PORT", 8080))

# Sessiyalar saqlanadigan fayl (DIQQAT: Render free diskida restart/redeploy'da
# bu fayl o'chib ketadi - README'dagi eslatmaga qarang)
SESSIONS_FILE = os.environ.get("SESSIONS_FILE", "sessions.json")

# Berilsa (PostgreSQL ulanish satri), sessiyalar faylda emas, bazada saqlanadi
# va redeploy'da o'chmaydi.
DATABASE_URL = os.environ.get("DATABASE_URL", "").strip()

# "Manba xabar -> backup nusxa" moslashtirish xaritasi saqlanadigan fayl
# (copy_store.py). Xuddi SESSIONS_FILE kabi Render bepul diskida vaqtinchalik.
COPIES_FILE = os.environ.get("COPIES_FILE", "copies.json")

# Har bir foydalanuvchi uchun saqlanadigan moslashtirish yozuvlarining
# yuqori chegarasi (eskisi tashlab yuboriladi) - faylning cheksiz
# o'sib ketishining oldini oladi.
MAX_COPIES_PER_USER = int(os.environ.get("MAX_COPIES_PER_USER", "20000"))

# "Xabar tahrirlari tarixi" saqlanadigan fayl (edit_store.py). Xuddi
# COPIES_FILE kabi Render bepul diskida vaqtinchalik.
EDITS_FILE = os.environ.get("EDITS_FILE", "edits.json")

# Bitta xabar uchun saqlanadigan tahrir versiyalarining yuqori chegarasi
# (eng eskisi tashlab yuboriladi).
MAX_EDITS_PER_MESSAGE = int(os.environ.get("MAX_EDITS_PER_MESSAGE", "20"))

# Har bir foydalanuvchi uchun "tahrirlangan xabarlar" sonining yuqori
# chegarasi (eng uzoq vaqt tahrirlanmagani tashlab yuboriladi).
MAX_EDITED_MESSAGES_PER_USER = int(
    os.environ.get("MAX_EDITED_MESSAGES_PER_USER", "20000")
)

# Har necha soniyada "offline" statusni qayta tasdiqlab turish kerak (shu
# bilan birga ulanish tirikligi ham tekshiriladi)
STATUS_REFRESH_SECONDS = int(os.environ.get("STATUS_REFRESH_SECONDS", "50"))

# Yuborish navbati (flood-wait paytida xabarlar shu yerda kutadi)
MAX_QUEUE = int(os.environ.get("MAX_QUEUE", "2000"))
MAX_SEND_ATTEMPTS = int(os.environ.get("MAX_SEND_ATTEMPTS", "5"))

# QR-login oqimi: yashash muddati va bir vaqtdagi tugallanmagan oqimlar soni
QR_FLOW_TTL_SECONDS = int(os.environ.get("QR_FLOW_TTL_SECONDS", "180"))
# Ulanish tayyor bo'lgach, ilova kalitni (api_token) olib ketishi uchun muhlat.
QR_COLLECT_GRACE_SECONDS = int(os.environ.get("QR_COLLECT_GRACE_SECONDS", "60"))
MAX_PENDING_FLOWS = int(os.environ.get("MAX_PENDING_FLOWS", "20"))
# Bitta akkaunt nomidan bir vaqtda ochiq turishi mumkin bo'lgan urinishlar
MAX_FLOWS_PER_USER = int(os.environ.get("MAX_FLOWS_PER_USER", "3"))
# Bitta IP'dan daqiqasiga nechta ulanish urinishi boshlanishi mumkin
QR_START_PER_MINUTE = int(os.environ.get("QR_START_PER_MINUTE", "10"))
MAX_PASSWORD_ATTEMPTS = int(os.environ.get("MAX_PASSWORD_ATTEMPTS", "5"))

# Ixtiyoriy: server faqat shu Telegram ID'larga xizmat qilsin (vergul bilan).
# Bo'sh bo'lsa - hamma ulana oladi.
ALLOWED_USER_IDS = frozenset(
    part.strip()
    for part in os.environ.get("ALLOWED_USER_IDS", "").split(",")
    if part.strip()
)
