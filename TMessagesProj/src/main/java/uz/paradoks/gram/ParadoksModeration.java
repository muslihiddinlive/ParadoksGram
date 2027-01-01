package uz.paradoks.gram;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.SerializedData;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ChatActivity;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/**
 * Guard-bot uslubidagi buyruqlar (.ban, .mute, .ad ...). Faqat tegishli admin huquqi bor akkauntda ishlaydi;
 * aks holda matn oddiy xabar bo'lib ketadi. Huquqni yakuniy tekshirish baribir Telegram serverida.
 */
public final class ParadoksModeration {

    private static final int WARN_LIMIT = 3;
    private static final int WARN_MUTE_SECONDS = 86400;
    private static final int PURGE_MAX = 1000;
    private static final int LOG_MAX = 200;

    private ParadoksModeration() {
    }

    /** Bitta buyruqning konteksti. */
    private static final class Run {
        ChatActivity fragment;
        int account;
        TLRPC.Chat chat;
        ParadoksModCommand cmd;
        MessageObject reply;
        TLRPC.User target;
    }

    /** true = matn buyruq sifatida qabul qilindi va chatga yuborilmaydi. */
    public static boolean handle(ChatActivity fragment, int account, CharSequence text, MessageObject reply) {
        final ParadoksModCommand cmd = ParadoksModCommand.parse(text);
        if (cmd == null || fragment == null || fragment.getParentActivity() == null) {
            return false;
        }
        if (reply != null && reply.isTopicMainMessage) {
            reply = null; // forumdagi mavzu boshi "reply" hisoblanmaydi
        }
        final Run r = new Run();
        r.fragment = fragment;
        r.account = account;
        r.chat = fragment.getCurrentChat();
        r.cmd = cmd;
        r.reply = reply;
        final boolean hasTarget = reply != null || cmd.target != null;

        if (cmd.name.equals("info")) {
            TLRPC.User peer = fragment.getCurrentUser();
            if (!hasTarget && peer == null) {
                return false;
            }
            resolveTarget(r, peer, user -> ParadoksUserCard.show(fragment, account, user));
            return true;
        }
        if (r.chat == null || ChatObject.isChannelAndNotMegaGroup(r.chat) || !allowed(r.chat, cmd.name)) {
            return false;
        }

        // ".mute 10" yoki ".mute 0m": muddat noto'g'ri yozilgan, indamay umrbod qilib yubormaymiz.
        if (cmd.seconds == 0 && (cmd.name.equals("mute") || cmd.name.equals("ban") || cmd.name.equals("ro"))
                && cmd.rest.matches("\\d+\\S{0,3}(\\s.*)?")) {
            result(r, "Muddat tushunarsiz. Misol: 10m, 2h, 3d, 1w. Muddatsiz uchun raqam yozmang.");
            return true;
        }

        switch (cmd.name) {
            case "log":
                showLog(r);
                return true;
            case "ro":
                readOnly(r);
                return true;
            case "unro":
                restoreRights(account, r.chat.id, r);
                return true;
            case "del":
            case "pin":
            case "unpin":
            case "purge":
                if (reply == null) {
                    result(r, "Xabarga reply qilib yozing.");
                } else {
                    messageCommand(r);
                }
                return true;
            default:
                if (!hasTarget) {
                    result(r, "Kimligini ko'rsating: reply, @username yoki id.");
                    return true;
                }
                resolveTarget(r, null, user -> {
                    r.target = user;
                    if (user.id == UserConfig.getInstance(account).getClientUserId()) {
                        result(r, "O'zingizga qo'llab bo'lmaydi.");
                    } else {
                        userCommand(r);
                    }
                });
                return true;
        }
    }

    private static boolean allowed(TLRPC.Chat chat, String name) {
        switch (name) {
            case "ad":
            case "unad":
                return ChatObject.canAddAdmins(chat);
            case "pin":
            case "unpin":
                return ChatObject.canPinMessages(chat);
            case "del":
            case "purge":
                return ChatObject.canUserDoAdminAction(chat, ChatObject.ACTION_DELETE_MESSAGES);
            case "log":
                return ChatObject.hasAdminRights(chat);
            default:
                return ChatObject.canUserDoAdminAction(chat, ChatObject.ACTION_BLOCK_USERS);
        }
    }

    // ------------------------------------------------------------------ kimga

    private interface UserReady {
        void run(TLRPC.User user);
    }

    private static void resolveTarget(Run r, TLRPC.User fallback, UserReady ready) {
        final MessagesController mc = MessagesController.getInstance(r.account);
        final String t = r.cmd.target;
        if (t != null && t.startsWith("@")) {
            final String username = t.substring(1);
            TLObject known = mc.getUserOrChat(username);
            if (known instanceof TLRPC.User) {
                ready.run((TLRPC.User) known);
                return;
            }
            TLRPC.TL_contacts_resolveUsername req = new TLRPC.TL_contacts_resolveUsername();
            req.username = username;
            ConnectionsManager.getInstance(r.account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                if (response instanceof TLRPC.TL_contacts_resolvedPeer) {
                    TLRPC.TL_contacts_resolvedPeer res = (TLRPC.TL_contacts_resolvedPeer) response;
                    mc.putUsers(res.users, false);
                    if (res.peer instanceof TLRPC.TL_peerUser) {
                        TLRPC.User user = mc.getUser(res.peer.user_id);
                        if (user != null) {
                            ready.run(user);
                            return;
                        }
                    }
                }
                result(r, t + " foydalanuvchisi topilmadi.");
            }));
            return;
        }
        long id = 0;
        if (t != null) {
            id = Long.parseLong(t);
        } else if (r.reply != null) {
            id = r.reply.getFromChatId();
        } else if (fallback != null) {
            ready.run(fallback);
            return;
        }
        if (id <= 0) {
            result(r, "Bu xabar kanal yoki anonim admin nomidan yozilgan.");
            return;
        }
        TLRPC.User user = mc.getUser(id);
        if (user != null) {
            ready.run(user);
            return;
        }
        final long userId = id;
        MessagesStorage storage = MessagesStorage.getInstance(r.account);
        storage.getStorageQueue().postRunnable(() -> {
            TLRPC.User stored = storage.getUser(userId);
            AndroidUtilities.runOnUIThread(() -> {
                if (stored != null) {
                    mc.putUser(stored, true);
                    ready.run(stored);
                } else {
                    result(r, "Bu id bo'yicha foydalanuvchi ma'lumoti telefonda yo'q. Reply yoki @username ishlating.");
                }
            });
        });
    }

    // ------------------------------------------------------------------ odamga qo'llanadigan buyruqlar

    private static void userCommand(Run r) {
        final boolean supergroup = ChatObject.isChannel(r.chat);
        final String who = UserObject.getUserName(r.target);
        final String reason = r.cmd.rest.isEmpty() ? "" : "\nSabab: " + r.cmd.rest;
        switch (r.cmd.name) {
            case "ban":
                if (supergroup) {
                    editBanned(r, banned(until(r)), () -> done(r, who + " ban qilindi (" + ParadoksModCommand.humanDuration(r.cmd.seconds) + ")." + reason));
                } else {
                    removeFromBasicGroup(r, () -> done(r, who + " guruhdan chiqarildi. Oddiy guruhda ban ro'yxati yo'q." + reason));
                }
                break;
            case "kick":
                if (supergroup) {
                    editBanned(r, banned(0), () -> editBanned(r, new TLRPC.TL_chatBannedRights(),
                            () -> done(r, who + " guruhdan chiqarildi." + reason)));
                } else {
                    removeFromBasicGroup(r, () -> done(r, who + " guruhdan chiqarildi." + reason));
                }
                break;
            case "mute":
            case "unmute":
            case "unban": {
                if (!supergroup) {
                    result(r, "Bu buyruq faqat superguruhda ishlaydi.");
                    return;
                }
                final boolean mute = r.cmd.name.equals("mute");
                final String msg = mute ? who + " yozishdan to'xtatildi (" + ParadoksModCommand.humanDuration(r.cmd.seconds) + ")." + reason
                        : r.cmd.name.equals("unmute") ? who + " yana yoza oladi." : who + " bandan chiqarildi.";
                editBanned(r, mute ? muted(until(r)) : new TLRPC.TL_chatBannedRights(), () -> done(r, msg));
                break;
            }
            case "warn":
                warn(r, who, reason);
                break;
            case "unwarn":
                warnPrefs().edit().remove(warnKey(r)).apply();
                done(r, who + " ogohlantirishlari o'chirildi.");
                break;
            case "ad":
                setAdmin(r, true, () -> done(r, who + " admin qilindi."));
                break;
            case "unad":
                setAdmin(r, false, () -> done(r, who + " adminlikdan olindi."));
                break;
        }
    }

    private static void warn(Run r, String who, String reason) {
        final int count = warnPrefs().getInt(warnKey(r), 0) + 1;
        if (count < WARN_LIMIT) {
            warnPrefs().edit().putInt(warnKey(r), count).apply();
            done(r, who + ": ogohlantirish " + count + "/" + WARN_LIMIT + "." + reason);
            return;
        }
        if (!ChatObject.isChannel(r.chat)) {
            warnPrefs().edit().putInt(warnKey(r), count).apply();
            done(r, who + ": ogohlantirish " + count + ". Oddiy guruhda mute yo'q, kerak bo'lsa .kick qiling." + reason);
            return;
        }
        editBanned(r, muted(now(r.account) + WARN_MUTE_SECONDS), () -> {
            warnPrefs().edit().remove(warnKey(r)).apply();
            done(r, who + ": " + WARN_LIMIT + "-ogohlantirish, 1 kunga mute qilindi." + reason);
        });
    }

    private static int now(int account) {
        return ConnectionsManager.getInstance(account).getCurrentTime();
    }

    private static int until(Run r) {
        return r.cmd.seconds > 0 ? now(r.account) + r.cmd.seconds : 0;
    }

    private static TLRPC.TL_chatBannedRights muted(int until) {
        TLRPC.TL_chatBannedRights b = new TLRPC.TL_chatBannedRights();
        b.send_messages = true;
        b.send_media = true;
        b.send_stickers = true;
        b.send_gifs = true;
        b.send_games = true;
        b.send_inline = true;
        b.send_polls = true;
        b.send_photos = true;
        b.send_videos = true;
        b.send_roundvideos = true;
        b.send_audios = true;
        b.send_voices = true;
        b.send_docs = true;
        b.send_plain = true;
        b.embed_links = true;
        b.send_reactions = true;
        b.until_date = until;
        return b;
    }

    private static TLRPC.TL_chatBannedRights banned(int until) {
        TLRPC.TL_chatBannedRights b = muted(until);
        b.view_messages = true;
        b.invite_users = true;
        b.pin_messages = true;
        b.change_info = true;
        return b;
    }

    private static void editBanned(Run r, TLRPC.TL_chatBannedRights rights, Runnable ok) {
        TLRPC.TL_channels_editBanned req = new TLRPC.TL_channels_editBanned();
        req.channel = MessagesController.getInstance(r.account).getInputChannel(r.chat.id);
        req.participant = MessagesController.getInputPeer(r.target);
        req.banned_rights = rights;
        send(r, req, ok);
    }

    private static void removeFromBasicGroup(Run r, Runnable ok) {
        TLRPC.TL_messages_deleteChatUser req = new TLRPC.TL_messages_deleteChatUser();
        req.chat_id = r.chat.id;
        req.user_id = MessagesController.getInstance(r.account).getInputUser(r.target);
        send(r, req, ok);
    }

    private static void setAdmin(Run r, boolean make, Runnable ok) {
        final MessagesController mc = MessagesController.getInstance(r.account);
        if (!ChatObject.isChannel(r.chat)) {
            TLRPC.TL_messages_editChatAdmin req = new TLRPC.TL_messages_editChatAdmin();
            req.chat_id = r.chat.id;
            req.user_id = mc.getInputUser(r.target);
            req.is_admin = make;
            send(r, req, ok);
            return;
        }
        TLRPC.TL_chatAdminRights a = new TLRPC.TL_chatAdminRights();
        if (make) {
            // Faqat o'zimizda bor huquqlarni beramiz; "admin qo'shish" va "ma'lumotni o'zgartirish" berilmaydi.
            final boolean owner = r.chat.creator;
            final TLRPC.TL_chatAdminRights mine = r.chat.admin_rights;
            a.delete_messages = owner || mine != null && mine.delete_messages;
            a.ban_users = owner || mine != null && mine.ban_users;
            a.invite_users = owner || mine != null && mine.invite_users;
            a.pin_messages = owner || mine != null && mine.pin_messages;
            a.manage_call = owner || mine != null && mine.manage_call;
            a.other = true;
        }
        TLRPC.TL_channels_editAdmin req = new TLRPC.TL_channels_editAdmin();
        req.channel = mc.getInputChannel(r.chat.id);
        req.user_id = mc.getInputUser(r.target);
        req.admin_rights = a;
        if (make && !r.cmd.rest.isEmpty()) {
            req.flags |= 1;
            req.rank = r.cmd.rest.length() > 16 ? r.cmd.rest.substring(0, 16) : r.cmd.rest;
        }
        send(r, req, ok);
    }

    // ------------------------------------------------------------------ xabarga qo'llanadigan buyruqlar

    private static void messageCommand(Run r) {
        final MessagesController mc = MessagesController.getInstance(r.account);
        final long dialogId = -r.chat.id;
        final int id = r.reply.getId();
        final int topicId = ChatObject.isForum(r.chat) ? (int) r.fragment.getTopicId() : 0;
        switch (r.cmd.name) {
            case "pin":
            case "unpin": {
                final boolean unpin = r.cmd.name.equals("unpin");
                TLRPC.TL_messages_updatePinnedMessage req = new TLRPC.TL_messages_updatePinnedMessage();
                req.peer = mc.getInputPeer(dialogId);
                req.id = id;
                req.unpin = unpin;
                req.silent = true;
                send(r, req, () -> {
                    ArrayList<Integer> ids = new ArrayList<>();
                    ids.add(id);
                    MessagesStorage.getInstance(r.account).updatePinnedMessages(dialogId, ids, !unpin, -1, 0, false, null);
                    done(r, unpin ? "Xabar pindan olindi." : "Xabar pin qilindi.");
                });
                break;
            }
            case "del": {
                ArrayList<Integer> ids = new ArrayList<>();
                ids.add(id);
                mc.deleteMessages(ids, null, null, dialogId, topicId, true, 0);
                done(r, "Xabarni o'chirish yuborildi.");
                break;
            }
            case "purge": {
                // Oddiy guruhda xabar id'lari butun akkaunt bo'yicha umumiy: oraliq boshqa chatlarni ham o'chirib yuboradi.
                if (!ChatObject.isChannel(r.chat) || ChatObject.isForum(r.chat)) {
                    result(r, ".purge faqat mavzusiz superguruhda ishlaydi.");
                    return;
                }
                TLRPC.Dialog dialog = mc.dialogs_dict.get(dialogId);
                final int top = dialog == null ? 0 : dialog.top_message;
                if (top < id) {
                    result(r, "Oxirgi xabar aniqlanmadi.");
                    return;
                }
                final int count = top - id + 1;
                if (count > PURGE_MAX) {
                    result(r, "Juda ko'p: " + count + " ta. Bir martada ko'pi bilan " + PURGE_MAX + " ta.");
                    return;
                }
                new AlertDialog.Builder(r.fragment.getParentActivity())
                        .setTitle("Tozalash")
                        .setMessage("Shu xabardan oxirigacha (" + count + " tagacha) hamma uchun o'chirilsinmi? Qaytarib bo'lmaydi.")
                        .setPositiveButton("O'chirish", (d, w) -> {
                            for (int from = id; from <= top; from += 100) {
                                ArrayList<Integer> ids = new ArrayList<>();
                                for (int i = from; i <= top && i < from + 100; i++) {
                                    ids.add(i);
                                }
                                mc.deleteMessages(ids, null, null, dialogId, 0, true, 0);
                            }
                            done(r, count + " tagacha xabarni o'chirish yuborildi.");
                        })
                        .setNegativeButton("Bekor qilish", null)
                        .show();
                break;
            }
        }
    }

    // ------------------------------------------------------------------ faqat o'qish rejimi

    private static SharedPreferences roPrefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("paradoks_mod_ro", Context.MODE_PRIVATE);
    }

    /** Guruhning umumiy huquqlarini saqlab qo'yib, hammaga yozishni yopadi. */
    private static void readOnly(Run r) {
        final String key = r.account + "_" + r.chat.id;
        final TLRPC.TL_chatBannedRights current = r.chat.default_banned_rights;
        if (roPrefs().contains(key)) {
            result(r, "Guruh allaqachon yopilgan. Ochish: .unro");
            return;
        }
        SerializedData data = new SerializedData();
        (current != null ? current : new TLRPC.TL_chatBannedRights()).serializeToStream(data);
        final String saved = Base64.encodeToString(data.toByteArray(), Base64.NO_WRAP);
        data.cleanup();

        TLRPC.TL_chatBannedRights closed = muted(0);
        closed.until_date = Integer.MAX_VALUE;
        if (current != null) { // oldindan taqiqlangan narsalar taqiqligicha qoladi
            closed.change_info = current.change_info;
            closed.invite_users = current.invite_users;
            closed.pin_messages = current.pin_messages;
            closed.manage_topics = current.manage_topics;
        }
        final long deadline = r.cmd.seconds > 0 ? System.currentTimeMillis() + r.cmd.seconds * 1000L : 0;
        setDefaultRights(r, closed, () -> {
            roPrefs().edit().putString(key, deadline + ":" + saved).apply();
            if (deadline > 0) {
                schedule(r.account, r.chat.id, deadline);
                done(r, "Guruh " + ParadoksModCommand.humanDuration(r.cmd.seconds)
                        + "ga yopildi. Vaqtida ochilishi uchun ParadoksGram ishlab turishi kerak.");
            } else {
                done(r, "Guruh yozishga yopildi. Ochish: .unro");
            }
        });
    }

    private static void setDefaultRights(Run r, TLRPC.TL_chatBannedRights rights, Runnable ok) {
        TLRPC.TL_messages_editChatDefaultBannedRights req = new TLRPC.TL_messages_editChatDefaultBannedRights();
        req.peer = MessagesController.getInstance(r.account).getInputPeer(-r.chat.id);
        req.banned_rights = rights;
        send(r, req, ok);
    }

    /** r == null: taymer orqali, oynasiz. */
    private static void restoreRights(int account, long chatId, Run r) {
        final String key = account + "_" + chatId;
        final String value = roPrefs().getString(key, null);
        if (value == null) {
            if (r != null) {
                result(r, "Saqlangan huquqlar yo'q: guruh bu telefonda .ro bilan yopilmagan.");
            }
            return;
        }
        final TLRPC.TL_chatBannedRights rights;
        try {
            SerializedData data = new SerializedData(Base64.decode(value.substring(value.indexOf(':') + 1), Base64.NO_WRAP));
            rights = TLRPC.TL_chatBannedRights.TLdeserialize(data, data.readInt32(false), false);
            data.cleanup();
        } catch (Exception e) {
            FileLog.e(e);
            return;
        }
        if (rights == null) {
            return;
        }
        final Runnable ok = () -> {
            roPrefs().edit().remove(key).apply();
            if (r != null) {
                done(r, "Guruh yozishga ochildi.");
            }
        };
        if (r != null) {
            setDefaultRights(r, rights, ok);
            return;
        }
        final MessagesController mc = MessagesController.getInstance(account);
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            final TLRPC.Chat stored = storage.getChat(chatId);
            AndroidUtilities.runOnUIThread(() -> {
                if (mc.getChat(chatId) == null && stored != null) {
                    mc.putChat(stored, true);
                }
                TLRPC.TL_messages_editChatDefaultBannedRights req = new TLRPC.TL_messages_editChatDefaultBannedRights();
                req.peer = mc.getInputPeer(-chatId);
                req.banned_rights = rights;
                ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                    if (response instanceof TLRPC.Updates) {
                        mc.processUpdates((TLRPC.Updates) response, false);
                        AndroidUtilities.runOnUIThread(ok);
                    }
                });
            });
        });
    }

    private static void schedule(int account, long chatId, long deadline) {
        AndroidUtilities.runOnUIThread(() -> {
            // .unro yoki yangi .ro qilingan bo'lsa, eski taymer hech narsa qilmaydi
            String value = roPrefs().getString(account + "_" + chatId, "");
            if (value.startsWith(deadline + ":") && UserConfig.getInstance(account).isClientActivated()) {
                restoreRights(account, chatId, null);
            }
        }, Math.max(0, deadline - System.currentTimeMillis()));
    }

    /** Ilova ochilganda muddatli .ro larni qayta rejalaydi. */
    public static void resumeReadOnly() {
        for (java.util.Map.Entry<String, ?> e : roPrefs().getAll().entrySet()) {
            try {
                String[] key = e.getKey().split("_");
                String value = (String) e.getValue();
                long deadline = Long.parseLong(value.substring(0, value.indexOf(':')));
                if (deadline > 0) {
                    schedule(Integer.parseInt(key[0]), Long.parseLong(key[1]), deadline);
                }
            } catch (Exception ex) {
                FileLog.e(ex);
            }
        }
    }

    // ------------------------------------------------------------------ so'rov, natija oynasi, jurnal

    private static void send(Run r, TLObject req, Runnable ok) {
        ConnectionsManager.getInstance(r.account).sendRequest(req, (response, error) -> {
            if (error == null) {
                final MessagesController mc = MessagesController.getInstance(r.account);
                if (response instanceof TLRPC.Updates) {
                    mc.processUpdates((TLRPC.Updates) response, false);
                }
                AndroidUtilities.runOnUIThread(() -> {
                    ok.run();
                    mc.loadFullChat(r.chat.id, 0, true);
                });
            } else {
                AndroidUtilities.runOnUIThread(() -> result(r, "Bajarilmadi: " + errorText(error.text)));
            }
        });
    }

    private static String errorText(String code) {
        if (code == null) {
            return "noma'lum xato";
        }
        if (code.startsWith("CHAT_ADMIN_REQUIRED") || code.startsWith("RIGHT_FORBIDDEN")) {
            return "huquqingiz yetmaydi.";
        }
        if (code.startsWith("USER_ADMIN_INVALID")) {
            return "bu adminni siz boshqara olmaysiz.";
        }
        if (code.startsWith("USER_NOT_PARTICIPANT")) {
            return "u guruh a'zosi emas.";
        }
        return code;
    }

    private static void result(Run r, String message) {
        final Activity activity = r.fragment.getParentActivity();
        if (activity == null || activity.isFinishing()) {
            return;
        }
        new AlertDialog.Builder(activity)
                .setTitle("Moderatsiya: ." + r.cmd.name)
                .setMessage(message)
                .setPositiveButton("OK", null)
                .show();
    }

    /** Muvaffaqiyatli amal: jurnalga yozadi va oynada ko'rsatadi. */
    private static void done(Run r, String message) {
        try {
            SharedPreferences prefs = logPrefs();
            String key = r.account + "_" + r.chat.id;
            JSONArray old = new JSONArray(prefs.getString(key, "[]"));
            JSONArray next = new JSONArray();
            for (int i = Math.max(0, old.length() - LOG_MAX + 1); i < old.length(); i++) {
                next.put(old.getJSONObject(i));
            }
            next.put(new JSONObject().put("t", System.currentTimeMillis()).put("m", "." + r.cmd.name + " — " + message));
            prefs.edit().putString(key, next.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
        result(r, message);
    }

    private static void showLog(Run r) {
        StringBuilder sb = new StringBuilder();
        try {
            JSONArray log = new JSONArray(logPrefs().getString(r.account + "_" + r.chat.id, "[]"));
            SimpleDateFormat format = new SimpleDateFormat("dd.MM HH:mm", Locale.US);
            for (int i = log.length() - 1; i >= 0; i--) {
                JSONObject o = log.getJSONObject(i);
                sb.append(format.format(new Date(o.getLong("t")))).append("  ").append(o.getString("m")).append("\n\n");
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        result(r, sb.length() == 0 ? "Hozircha yozuv yo'q. Faqat shu telefondan bajarilgan amallar saqlanadi." : sb.toString().trim());
    }

    private static SharedPreferences logPrefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("paradoks_mod_log", Context.MODE_PRIVATE);
    }

    private static SharedPreferences warnPrefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("paradoks_mod_warn", Context.MODE_PRIVATE);
    }

    private static String warnKey(Run r) {
        return r.account + "_" + r.chat.id + "_" + r.target.id;
    }
}
