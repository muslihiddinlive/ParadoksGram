package org.telegram.messenger;

import android.content.SharedPreferences;
import android.util.Base64;
import android.widget.Toast;

import org.json.JSONObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Media bazasi": server akkauntga alohida seans bilan kirib, kiruvchi
 * xabarlarni tanlangan chatga nusxalaydi (qurilma o'chiq bo'lsa ham).
 *
 * Ulanish Telegramning rasmiy "QR orqali kirish" mexanizmi bilan bo'ladi:
 * ilovaning jonli auth_key'i serverga HECH QACHON yuborilmaydi. Server
 * /sessions/qr/start da QR token va shu urinishga tegishli flow_secret
 * beradi, ilova tokenni o'z sessiyasi orqali auth.acceptLoginToken bilan
 * tasdiqlaydi va /sessions/qr/poll orqali natijani kutadi. Muvaffaqiyatda
 * server api_token beradi; undan keyingi barcha so'rovlar shu token bilan
 * ("Authorization: Bearer") yuboriladi.
 *
 * Holat har bir Telegram akkaunt uchun alohida saqlanadi (user id bo'yicha).
 */
public class MediaBackupController {

    public interface Callback {
        void onSuccess();
        void onError(String message);
        /** Akkauntda bulutli parol (2FA) yoqilgan bo'lsa - parol so'rash kerak. */
        default void onPasswordRequired() {
        }
        /** Parol noto'g'ri, lekin qayta urinish mumkin. */
        default void onPasswordRejected(String message) {
            onError(message);
        }
    }

    public interface StatusCallback {
        /** state: connected | reconnecting | target_unavailable | revoked | disconnected */
        void onStatus(String state, String error);
        void onError(String message);
    }

    /** Server manzili. Faqat https. */
    private static final String BACKEND_URL = "https://paradoksgram.onrender.com";

    private static final String PREFS_NAME = "mediabackup";
    private static final String KEY_TOKEN = "token_";
    private static final String KEY_TARGET = "target_";

    private static volatile MediaBackupController instance;

    public static MediaBackupController getInstance() {
        if (instance == null) {
            synchronized (MediaBackupController.class) {
                if (instance == null) {
                    instance = new MediaBackupController();
                }
            }
        }
        return instance;
    }

    public static String getServerHost() {
        try {
            return new URL(BACKEND_URL).getHost();
        } catch (Exception e) {
            return BACKEND_URL;
        }
    }

    private SharedPreferences prefs() {
        SharedPreferences prefs = ApplicationLoader.applicationContext.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE);
        if (prefs.contains("enabled") || prefs.contains("target_chat_id")) {
            // Eski (tokensiz, barcha akkauntlar uchun umumiy) holat: server uni endi
            // tanimaydi. Foydalanuvchi qayta ulanishi kerak.
            prefs.edit().remove("enabled").remove("target_chat_id").apply();
        }
        return prefs;
    }

    private static long userIdOf(int account) {
        return UserConfig.getInstance(account).getClientUserId();
    }

    private String tokenOf(long userId) {
        return prefs().getString(KEY_TOKEN + userId, null);
    }

    /** Shu akkaunt uchun media bazasi ulanganmi (qurilmadagi yozuv bo'yicha). */
    public boolean isEnabled(int account) {
        long userId = userIdOf(account);
        return userId != 0 && tokenOf(userId) != null;
    }

    /** Ulanish paytida tanlangan chat (dialogId), yo'q bo'lsa 0. */
    public long getTargetChatId(int account) {
        return prefs().getLong(KEY_TARGET + userIdOf(account), 0);
    }

    private void saveConnection(long userId, String token, long dialogId) {
        prefs().edit().putString(KEY_TOKEN + userId, token).putLong(KEY_TARGET + userId, dialogId).apply();
    }

    /** Faqat qurilmadagi yozuvni o'chiradi (serverga tegmaydi). */
    public void forgetLocally(int account) {
        long userId = userIdOf(account);
        prefs().edit().remove(KEY_TOKEN + userId).remove(KEY_TARGET + userId).apply();
    }

    /**
     * Android dialogId'sini serverga (Telethon) mos "marked" ID ga o'giradi:
     * kanal/superguruh -100... ko'rinishida bo'lishi shart. 0 - chat topilmadi.
     */
    public static long toServerChatId(int account, long dialogId) {
        if (dialogId >= 0) {
            return dialogId;
        }
        TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
        if (chat == null) {
            return 0;
        }
        return ChatObject.isChannel(chat) ? -1000000000000L + dialogId : dialogId;
    }

    // ---- ulanish ----

    private static final class Flow {
        final int account;
        final long userId;
        final long dialogId;
        final String secret;

        Flow(int account, long userId, long dialogId, String secret) {
            this.account = account;
            this.userId = userId;
            this.dialogId = dialogId;
            this.secret = secret;
        }
    }

    private volatile Flow flow;
    private volatile boolean connecting;

    /**
     * Foydalanuvchi roziligini aniq tasdiqlagandan KEYIN chaqiriladi.
     * dialogId - foydalanuvchi tanlagan nusxa saqlanadigan chat.
     */
    public void connectViaQr(int account, long dialogId, Callback callback) {
        long userId = userIdOf(account);
        long serverChatId = toServerChatId(account, dialogId);
        if (userId == 0) {
            notifyResult(callback, "Akkaunt topilmadi.");
            return;
        }
        if (serverChatId == 0) {
            notifyResult(callback, "Tanlangan chat ma'lumoti topilmadi. Chatni bir marta oching va qayta urinib ko'ring.");
            return;
        }
        if (connecting) {
            notifyResult(callback, "Ulanish allaqachon davom etyapti.");
            return;
        }
        connecting = true;

        Utilities.globalQueue.postRunnable(() -> {
            try {
                JSONObject startBody = new JSONObject();
                startBody.put("user_key", String.valueOf(userId));
                startBody.put("target_chat_id", serverChatId);

                Response startResponse = request("POST", "/sessions/qr/start", startBody, null);
                if (startResponse.code != 200) {
                    finish(callback, extractMessage(startResponse.body, startResponse.code));
                    return;
                }
                JSONObject startJson = new JSONObject(startResponse.body);
                byte[] tokenBytes = Base64.decode(startJson.getString("token"), Base64.URL_SAFE | Base64.NO_WRAP);
                String flowSecret = startJson.optString("flow_secret", "");
                if (flowSecret.isEmpty()) {
                    finish(callback, "Server eski versiyada. Server yangilangach urinib ko'ring.");
                    return;
                }
                flow = new Flow(account, userId, dialogId, flowSecret);

                TLRPC.TL_auth_acceptLoginToken req = new TLRPC.TL_auth_acceptLoginToken();
                req.token = tokenBytes;
                ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                    if (error != null) {
                        finish(callback, "Telegram tasdiqlashni rad etdi: " + error.text);
                        return;
                    }
                    pollQr(flow, callback, 0, 0);
                });
            } catch (Exception e) {
                FileLog.e(e);
                finish(callback, "Ulanishda xatolik: " + e.getMessage());
            }
        });
    }

    private static final int QR_POLL_MAX_ATTEMPTS = 60;      // ~90 soniya
    private static final int QR_POLL_MAX_NETWORK_ERRORS = 4;
    private static final long QR_POLL_INTERVAL_MS = 1500;

    /** Server hech qachon uzoq bloklamaydi: qisqa so'rovlar bilan natijani kutamiz. */
    private void pollQr(Flow current, Callback callback, int attempt, int networkErrors) {
        Utilities.globalQueue.postRunnable(() -> {
            if (current == null || flow != current) {
                return; // yangi urinish boshlangan
            }
            try {
                JSONObject body = new JSONObject();
                body.put("user_key", String.valueOf(current.userId));
                body.put("flow_secret", current.secret);
                Response response = request("POST", "/sessions/qr/poll", body, null);
                String status = parseStatus(response.body);

                if ("connected".equals(status)) {
                    String token = new JSONObject(response.body).optString("api_token", "");
                    if (token.isEmpty()) {
                        finish(callback, "Server kalit bermadi. Server yangilangach urinib ko'ring.");
                        return;
                    }
                    saveConnection(current.userId, token, current.dialogId);
                    finish(callback, null);
                } else if ("password_required".equals(status)) {
                    connecting = false;
                    if (callback != null) {
                        AndroidUtilities.runOnUIThread(callback::onPasswordRequired);
                    }
                } else if ("confirm_required".equals(status)) {
                    confirmWithSavedCode(current, callback, 0);
                } else if ("waiting".equals(status)) {
                    if (attempt + 1 >= QR_POLL_MAX_ATTEMPTS) {
                        finish(callback, "Tasdiqlash vaqti tugadi. Qaytadan urinib ko'ring.");
                        return;
                    }
                    Utilities.globalQueue.postRunnable(() -> pollQr(current, callback, attempt + 1, 0), QR_POLL_INTERVAL_MS);
                } else if (status.isEmpty() && response.code >= 500) {
                    // Server uyg'onayotganda proksi HTML xato sahifasini qaytarishi mumkin.
                    retryPoll(current, callback, attempt, networkErrors, "Server javob bermadi (kod: " + response.code + ")");
                } else {
                    finish(callback, extractMessage(response.body, response.code));
                }
            } catch (Exception e) {
                FileLog.e(e);
                retryPoll(current, callback, attempt, networkErrors, "Serverdan javob olib bo'lmadi: " + e.getMessage());
            }
        });
    }

    /** Vaqtinchalik tarmoq yoki server xatosi ulanishni bekor qilmasin. */
    private void retryPoll(Flow current, Callback callback, int attempt, int networkErrors, String message) {
        if (networkErrors + 1 < QR_POLL_MAX_NETWORK_ERRORS && attempt + 1 < QR_POLL_MAX_ATTEMPTS) {
            Utilities.globalQueue.postRunnable(() -> pollQr(current, callback, attempt + 1, networkErrors + 1), QR_POLL_INTERVAL_MS);
        } else {
            finish(callback, message);
        }
    }

    private static final Pattern CONFIRM_CODE = Pattern.compile("^PG-CONFIRM:([0-9A-F]{8})");
    private static final int CONFIRM_MAX_ATTEMPTS = 5;

    /**
     * Server Saqlangan xabarlarga yuborgan kodni o'qib qaytaradi. Kodni faqat shu
     * akkaunt egasi ko'ra oladi - birovning QR'i tasdiqlansa ham ulanish ishga tushmaydi.
     */
    private void confirmWithSavedCode(Flow current, Callback callback, int attempt) {
        if (flow != current) {
            return;
        }
        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = new TLRPC.TL_inputPeerSelf();
        req.limit = 10;
        ConnectionsManager.getInstance(current.account).sendRequest(req, (response, error) -> {
            String code = null;
            if (response instanceof TLRPC.messages_Messages) {
                for (TLRPC.Message message : ((TLRPC.messages_Messages) response).messages) {
                    Matcher matcher = message.message == null ? null : CONFIRM_CODE.matcher(message.message);
                    if (matcher != null && matcher.find()) {
                        code = matcher.group(1); // birinchisi eng yangisi
                        break;
                    }
                }
            }
            if (code != null) {
                sendConfirmCode(current, callback, code);
            } else if (attempt + 1 < CONFIRM_MAX_ATTEMPTS) {
                Utilities.globalQueue.postRunnable(() -> confirmWithSavedCode(current, callback, attempt + 1), QR_POLL_INTERVAL_MS);
            } else {
                finish(callback, "Tasdiqlash kodi Saqlangan xabarlardan topilmadi.");
            }
        });
    }

    private void sendConfirmCode(Flow current, Callback callback, String code) {
        Utilities.globalQueue.postRunnable(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("user_key", String.valueOf(current.userId));
                body.put("flow_secret", current.secret);
                body.put("code", code);
                Response response = request("POST", "/sessions/qr/confirm", body, null);
                if (response.code == 200 && "ok".equals(parseStatus(response.body))) {
                    pollQr(current, callback, 0, 0);
                } else {
                    finish(callback, extractMessage(response.body, response.code));
                }
            } catch (Exception e) {
                FileLog.e(e);
                finish(callback, "Kodni yuborishda xatolik: " + e.getMessage());
            }
        });
    }

    /** callback.onPasswordRequired() dan keyin chaqiriladi. */
    public void submitQrPassword(String password, Callback callback) {
        Flow current = flow;
        if (current == null) {
            notifyResult(callback, "Ulanish urinishi topilmadi. Qaytadan boshlang.");
            return;
        }
        connecting = true;
        Utilities.globalQueue.postRunnable(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("user_key", String.valueOf(current.userId));
                body.put("flow_secret", current.secret);
                body.put("password", password);
                Response response = request("POST", "/sessions/qr/password", body, null);
                if (response.code == 200 && "ok".equals(parseStatus(response.body))) {
                    pollQr(current, callback, 0, 0);
                    return;
                }
                String message = extractMessage(response.body, response.code);
                boolean retry = false;
                try {
                    retry = new JSONObject(response.body).optBoolean("retry", false);
                } catch (Exception ignore) {
                }
                if (retry) {
                    connecting = false;
                    AndroidUtilities.runOnUIThread(() -> {
                        if (callback != null) {
                            callback.onPasswordRejected(message);
                        }
                    });
                } else {
                    finish(callback, message);
                }
            } catch (Exception e) {
                FileLog.e(e);
                finish(callback, "Parolni yuborishda xatolik: " + e.getMessage());
            }
        });
    }

    // ---- uzish va holat ----

    /**
     * Serverga seansni bekor qilishni buyuradi. Server javob bermasa,
     * qurilmadagi yozuv O'CHIRILMAYDI (onError) - foydalanuvchi forgetLocally()
     * ni alohida tanlashi mumkin.
     */
    public void disable(int account, Callback callback) {
        long userId = userIdOf(account);
        String token = tokenOf(userId);
        if (token == null) {
            forgetLocally(account);
            notifyResult(callback, null);
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            try {
                Response response = request("POST", "/sessions/" + userId + "/disconnect", new JSONObject(), token);
                if (response.code == 200 || response.code == 401) {
                    // 401: server bu ulanishni allaqachon tanimaydi - qurilmada ham o'chiramiz.
                    forgetLocally(account);
                    if (response.code == 200 && !new JSONObject(response.body).optBoolean("revoked", true)) {
                        AndroidUtilities.runOnUIThread(() -> Toast.makeText(ApplicationLoader.applicationContext,
                                "Server ma'lumotlari o'chirildi, lekin seans bekor bo'lmadi. Sozlamalar \u2192 Qurilmalar'dan uni uzing.",
                                Toast.LENGTH_LONG).show());
                    }
                    notifyResult(callback, null);
                } else {
                    notifyResult(callback, extractMessage(response.body, response.code));
                }
            } catch (Exception e) {
                FileLog.e(e);
                notifyResult(callback, "Serverga ulanib bo'lmadi: " + e.getMessage());
            }
        });
    }

    /** Serverdagi haqiqiy holatni so'raydi. Server tanimasa, qurilmadagi yozuv ham o'chiriladi. */
    public void refreshStatus(int account, StatusCallback callback) {
        long userId = userIdOf(account);
        String token = tokenOf(userId);
        if (token == null) {
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            try {
                Response response = request("GET", "/sessions/" + userId + "/status", null, token);
                if (response.code == 401) {
                    forgetLocally(account);
                    AndroidUtilities.runOnUIThread(() -> callback.onStatus("disconnected", null));
                } else if (response.code == 200) {
                    JSONObject json = new JSONObject(response.body);
                    String state = json.optString("state", "disconnected");
                    String error = json.isNull("error") ? null : json.optString("error", null);
                    AndroidUtilities.runOnUIThread(() -> callback.onStatus(state, error));
                } else {
                    AndroidUtilities.runOnUIThread(() -> callback.onError(extractMessage(response.body, response.code)));
                }
            } catch (Exception e) {
                FileLog.e(e);
                AndroidUtilities.runOnUIThread(() -> callback.onError("Serverga ulanib bo'lmadi"));
            }
        });
    }

    /** Backup chat o'zgargach serverni xabardor qiladi. */
    public void updateTarget(int account, long dialogId, Callback callback) {
        long userId = userIdOf(account);
        String token = tokenOf(userId);
        long serverChatId = toServerChatId(account, dialogId);
        if (token == null || serverChatId == 0) {
            notifyResult(callback, token == null ? null : "Tanlangan chat topilmadi.");
            return;
        }
        Utilities.globalQueue.postRunnable(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("target_chat_id", serverChatId);
                Response response = request("POST", "/sessions/" + userId + "/target", body, token);
                if (response.code == 200) {
                    prefs().edit().putLong(KEY_TARGET + userId, dialogId).apply();
                    notifyResult(callback, null);
                } else if (response.code == 401) {
                    forgetLocally(account);
                    notifyResult(callback, "Ulanish uzilgan. Qaytadan ulaning.");
                } else {
                    notifyResult(callback, extractMessage(response.body, response.code));
                }
            } catch (Exception e) {
                FileLog.e(e);
                notifyResult(callback, "Serverga ulanib bo'lmadi: " + e.getMessage());
            }
        });
    }

    // ---- yordamchilar ----

    private void finish(Callback callback, String error) {
        connecting = false;
        if (error != null) {
            flow = null;
        }
        notifyResult(callback, error);
    }

    private static String parseStatus(String body) {
        try {
            return new JSONObject(body == null || body.isEmpty() ? "{}" : body).optString("status", "");
        } catch (Exception e) {
            return "";
        }
    }

    private void notifyResult(Callback callback, String error) {
        if (callback == null) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            if (error == null) {
                callback.onSuccess();
            } else {
                callback.onError(error);
            }
        });
    }

    private static final class Response {
        final int code;
        final String body;

        Response(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private Response request(String method, String path, JSONObject body, String bearerToken) throws Exception {
        if (!BACKEND_URL.startsWith("https://")) {
            throw new IllegalStateException("Server manzili https bo'lishi shart");
        }
        URL url = new URL(BACKEND_URL + path);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setRequestMethod(method);
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(15000);
            connection.setInstanceFollowRedirects(false);
            if (bearerToken != null) {
                connection.setRequestProperty("Authorization", "Bearer " + bearerToken);
            }
            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = connection.getOutputStream()) {
                    os.write(data);
                }
            }
            int code = connection.getResponseCode();
            java.io.InputStream stream = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
            return new Response(code, readStream(stream));
        } finally {
            connection.disconnect();
        }
    }

    private static String readStream(java.io.InputStream stream) {
        if (stream == null) {
            return "";
        }
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            int len;
            while ((len = stream.read(buffer)) != -1) {
                out.write(buffer, 0, len);
            }
            return out.toString("UTF-8");
        } catch (Exception e) {
            return "";
        } finally {
            try {
                stream.close();
            } catch (Exception ignore) {
            }
        }
    }

    /** Server javobidagi {"message": "..."} qiymatini, bo'lmasa kod bo'yicha umumiy matn qaytaradi. */
    private static String extractMessage(String body, int code) {
        if (body != null && !body.isEmpty()) {
            try {
                String msg = new JSONObject(body).optString("message", null);
                if (msg != null && !msg.isEmpty()) {
                    return msg;
                }
            } catch (Exception ignore) {
            }
        }
        return "Server xato qaytardi (kod: " + code + ")";
    }
}
