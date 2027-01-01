# ParadoksGram Media Backend

Foydalanuvchi sozlamalardan "media bazasi"ni ulab, roziligini tasdiqlaganda ishga tushadigan server: foydalanuvchi
nomidan (userbot sifatida) kiradigan Telegram sessiyasi orqali yangi
xabarlarni (MEDIALI HAM, ODDIY MATNLI HAM) avtomatik forward qiladi,
qurilma o'chiq bo'lsa ham. Shu bilan birga akkauntning "online"/"last
seen" holatini yashirib turadi.

Bu sessiya butunlay serverda, foydalanuvchining akkounti nomidan mustaqil
ishlaydi (Telegram "Qurilmalar" ro'yxatida alohida seans sifatida
ko'rinadi) - shuning uchun u biror aniq qurilma yoki ilovaga (Android,
Windows va h.k.) bog'liq EMAS. Qaysi klientdan login qilingan bo'lishidan
qat'i nazar, forward va tiklash (pastga qarang) bir xil ishlaydi.

### Serverda saqlanadigan "manba -> nusxa" xaritasi

Har bir forward qilingan xabar uchun backend `copy_store.py` orqali
`(manba chat_id, manba msg_id) -> (nishon chat_id, nusxa msg_id)`
moslashtirishni serverda saqlaydi (`copies.json`). Shu tufayli: agar asl
xabar keyinchalik ASL chatdan o'chirilsa (backup chatdan EMAS), klient
`GET /sessions/{user_key}/copy?chat_id=...&msg_id=...` orqali backup
nusxasini so'rab topa oladi - HATTO o'sha xabar hech qachon o'sha
qurilmaga yuklab olinmagan yoki umuman boshqa qurilmadan login qilingan
bo'lsa ham, chunki xarita klientning lokal faylida emas, shu serverda.

## Render.com'da deploy qilish

1. Render'da **New > Web Service** yarating, shu repo va
   `feature/media-backend` branch'ni tanlang.
2. **Root Directory**: `backend`
3. **Build Command**: `pip install -r requirements.txt`
4. **Start Command**: `python main.py`
5. Muhit o'zgaruvchilarini (Environment) qo'shing:
   - `TG_API_ID` va `TG_API_HASH` — https://my.telegram.org dan oling
   - `SESSION_ENCRYPT_KEY` — quyidagi buyruq bilan generatsiya qiling:
     ```
     python -c "from cryptography.fernet import Fernet; print(Fernet.generate_key().decode())"
     ```
   - `PORT` ni qo'lda qo'yish shart emas, Render o'zi beradi.
6. Deploy tugagach, service URL'ingiz tayyor bo'ladi (masalan
   `https://sizning-app.onrender.com`).

## UptimeRobot ulash

UptimeRobot'da **HTTP(s)** turidagi monitor yarating:
- URL: `https://sizning-app.onrender.com/`
- Interval: 5 daqiqa

Bu Render'ning bo'sh (free) instansiyasini "sleep" holatiga ketishidan
saqlaydi.

> **Eslatma:** UptimeRobot faqat "sleep"ni to'xtatadi. Render free
> tarifida umumiy oylik ishlash soati chegarasi ham bo'lishi mumkin — buni
> Render dashboard'dan joriy holatiga qarab tekshiring, chunki shartlar
> vaqti-vaqti bilan o'zgaradi.

## API

Ulanish Telegramning rasmiy "QR orqali kirish" mexanizmi bilan bo'ladi.
Ilovaning jonli `auth_key`'i serverga yuborilmaydi: server o'zining
mustaqil seansini oladi (Sozlamalar → Qurilmalar'da "ParadoksGram Media
Backup" nomi bilan ko'rinadi).

- `GET /` — health check (UptimeRobot)
- `POST /sessions/qr/start` `{"user_key": "<telegram id>", "target_chat_id": <marked id>}`
  → `{"token", "flow_secret", "expires_in"}`. `flow_secret` faqat shu
  ulanish urinishiga tegishli sir.
- `POST /sessions/qr/poll` `{"user_key", "flow_secret"}` →
  `waiting | password_required | connected | error`. `connected` bilan
  birga **`api_token`** qaytadi (bir marta saqlanadi, serverda faqat
  SHA-256 xeshi turadi).
- `POST /sessions/qr/password` `{"user_key", "flow_secret", "password"}` —
  2FA yoqilgan bo'lsa (5 urinish).

Quyidagilarning hammasi `Authorization: Bearer <api_token>` talab qiladi;
token yo'q, noto'g'ri yoki boshqa foydalanuvchiniki bo'lsa — bir xil 401:

- `GET  /sessions/{user_key}/status` — `{connected, state, error, dropped, target_chat_id}`;
  `state`: `connected | reconnecting | target_unavailable | revoked | disconnected`
- `POST /sessions/{user_key}/target` `{"target_chat_id"}` — backup chatni almashtiradi
  (server chatni topib, unga yozib ko'radi; bo'lmasa 422)
- `POST /sessions/{user_key}/disconnect` — seansni Telegram'da bekor qiladi
  va serverdagi hamma ma'lumotni o'chiradi
- `GET  /sessions/{user_key}/copy?chat_id=&msg_id=` — o'chirilgan xabarning backup nusxasi
- `GET  /sessions/{user_key}/edits?chat_id=&msg_id=` — tahrirlar tarixi

Qo'shimcha himoyalar:

- QR'ni tasdiqlagan akkaunt ID'si `user_key` bilan mos kelmasa, yangi seans darhol bekor qilinadi.
- Ulanish "connected" deb faqat server backup chatni topib, unga yozib ko'rgandan keyin e'lon qilinadi.
- Backup chatga ulanish haqida xabar boradi, akkaunt egasining "Saqlangan xabarlar"iga ham
  ogohlantirish yoziladi (begona odam o'z chatini ulab qo'ygan bo'lsa, egasi biladi).
- Forward taqiqlangan (`noforwards`) chatlar va o'z-o'zini yo'q qiladigan media nusxalanmaydi.
- Ilova tokenni olmasa, ulanish 3 daqiqada o'zi uziladi.
- `/sessions/register` (jonli `auth_key`ni nusxalash) butunlay olib tashlangan.

Ixtiyoriy muhit o'zgaruvchisi: `ALLOWED_USER_IDS` — vergul bilan Telegram ID'lar;
berilsa server faqat shularga xizmat qiladi.

**Eski ulanishlar.** Bu versiyadan oldingi yozuvlarda token yo'q; ular ishga
tushirilmaydi. Foydalanuvchi ilovani yangilab, qayta ulanganda eski seans
Telegram'da bekor qilinadi.

### Testlar

`pip install pytest` va `python -m pytest backend/tests`. telethon/aiohttp
o'rnatilmagan bo'lsa soxta modullar ishlatiladi: bu mantiqiy oqimlarni
tekshiradi, haqiqiy Telegram bilan sinov EMAS.

## Muhim cheklov: sessiyalar saqlanishi

Sessiya satrlari (`sessions.json`) shifrlangan holda local diskda
saqlanadi. Render'ning **free** Web Service'larida disk doimiy emas —
har bir redeploy yoki uzoq muddatli qayta ishga tushishda bu fayl
o'chib ketishi va foydalanuvchilar qayta ulanishi kerak bo'lishi mumkin.
Productionga chiqishdan oldin buni hal qilish variantlari:

- Render'ning pullik tarifidagi **Persistent Disk** qo'shish, yoki
- Sessiyalarni tashqi bazada (masalan sizning boshqa botlaringizdagi
  kabi, alohida Telegram kanalida shifrlangan xabar sifatida yoki
  haqiqiy DB'da) saqlash.

## Xavfsizlik

- `SESSION_ENCRYPT_KEY`ni hech qachon repo'ga commit qilmang — faqat
  Render Environment Variables orqali bering.
- `TG_API_ID`/`TG_API_HASH` ham shu tarzda maxfiy saqlanadi.
- `sessions.json` `.gitignore`'da — tasodifan commit qilinmaydi.

## Server haqida ochiq aytiladigan narsalar

- Server akkauntingizning to'liq seansiga ega: u kiruvchi barcha xabarlarni
  ko'radi. 2FA yoqilgan bo'lsa, parol ham bir martalik server orqali o'tadi
  (saqlanmaydi, logga yozilmaydi).
- Seans diskda `SESSION_ENCRYPT_KEY` bilan shifrlangan. Persistent Disk bo'lmasa,
  redeploy'da yo'qoladi (yuqoriga qarang) — `SESSIONS_FILE`, `COPIES_FILE`,
  `EDITS_FILE` ni diskka yo'naltiring.
- "Online" holatini yashirish Telegram API shartlariga zid bo'lishi mumkin.

## Doimiy saqlash (DATABASE_URL)

Render muhit o'zgaruvchilariga `DATABASE_URL` (PostgreSQL ulanish satri) qo'shilsa,
sessiyalar bazada saqlanadi va redeploy'da o'chmaydi. Qo'shilmasa - avvalgidek faylda.
Nusxalar xaritasi va tahrirlar tarixi faylda qoladi.

## Ulanishni tasdiqlash

QR tasdiqlangach server Saqlangan xabarlarga `PG-CONFIRM:` kodi yuboradi va ilova uni
`POST /sessions/qr/confirm` ga qaytaradi. Kodsiz hech narsa nusxalanmaydi.
