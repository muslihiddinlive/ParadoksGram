package uz.paradoks.gram;

import android.content.Context;
import android.os.Bundle;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.LaunchActivity;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Chat clone: creates a new private supergroup named "&lt;original&gt;_clon" on the user's own account and
 * forwards every message (media and files included) of the source chat into it, oldest first.
 *
 * Allowed sources: public AND private groups/channels (as long as the chat lets members forward its messages)
 * and personal (one-to-one) chats.
 * Not allowed: secret chats and chats with restricted saving/forwarding ("noforwards"): Telegram refuses those
 * forwards, and the content protection is respected.
 *
 * Messages are forwarded with their original author shown ("Forwarded from"), up to 100 per request,
 * without artificial pauses between requests and with automatic waiting when Telegram asks for it (FLOOD_WAIT).
 */
public final class ParadoksClone {

    private static final int PAGE_LIMIT = 100;
    private static final int FORWARD_CHUNK = 100;
    private static final long CHUNK_PAUSE_MS = 0;

    private static volatile boolean running;
    private static volatile Job activeJob;
    private static volatile String progressText = "";
    private static volatile float progressFraction = -1;
    private static volatile String lastResultText = "";

    private static final String HISTORY_KEY = "clone_history";
    private static final String IDS_KEY = "clone_chat_ids";
    private static final int HISTORY_MAX = 50;

    public static boolean isRunning() {
        return running;
    }

    /** Text for the notification and the list while a clone is running. */
    public static String progressText() {
        return progressText;
    }

    public static float progressFraction() {
        return progressFraction;
    }

    public static String lastResultText() {
        return lastResultText;
    }

    public static void stopActive() {
        Job job = activeJob;
        if (job != null) {
            job.cancelled.set(true);
            progressText = "To'xtatilmoqda...";
        }
    }

    // ------------------------------------------------------------------ history of clones

    /** One line of the "Klonlangan chatlar" list. */
    public static final class Record {
        public long id;
        public long chatId;
        public String source = "";
        public String title = "";
        public String status = "";
        public String note = "";
        public int forwarded;
        public int failed;
        public int total;

        public String statusText() {
            String counts = (forwarded + failed) + " / " + total + (total > 0 ? " (" + ((forwarded + failed) * 100 / total) + "%)" : "");
            switch (status) {
                case "running":
                    return "davom etmoqda: " + counts;
                case "done":
                    return "tayyor: " + forwarded + " ta xabar" + (failed > 0 ? " (" + failed + " tasi o'tmadi)" : "");
                case "error":
                    return "xato: " + (note == null || note.isEmpty() ? "noma'lum" : note) + " (" + counts + ")";
                default:
                    return "to'xtatilgan: " + counts;
            }
        }
    }

    private static android.content.SharedPreferences historyPrefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("paradoks", Context.MODE_PRIVATE);
    }

    private static java.util.HashSet<Long> cloneIds;

    /** True for a group made by a clone: nothing else (media database, etc.) may ever post into it. */
    public static synchronized boolean isCloneChat(long dialogId) {
        if (cloneIds == null) {
            cloneIds = new java.util.HashSet<>();
            for (String id : historyPrefs().getStringSet(IDS_KEY, new java.util.HashSet<String>())) {
                try {
                    cloneIds.add(Long.parseLong(id));
                } catch (NumberFormatException ignore) {
                }
            }
            for (Record r : history()) {
                if (r.chatId != 0) {
                    cloneIds.add(-r.chatId);
                }
            }
        }
        return cloneIds.contains(dialogId);
    }

    public static synchronized ArrayList<Record> history() {
        ArrayList<Record> list = new ArrayList<>();
        try {
            org.json.JSONArray array = new org.json.JSONArray(historyPrefs().getString(HISTORY_KEY, "[]"));
            for (int i = 0; i < array.length(); i++) {
                org.json.JSONObject o = array.getJSONObject(i);
                Record r = new Record();
                r.id = Long.parseLong(o.optString("id", "0"));
                r.chatId = Long.parseLong(o.optString("chat", "0"));
                r.source = o.optString("source", "");
                r.title = o.optString("title", "");
                r.status = o.optString("status", "");
                r.note = o.optString("note", "");
                r.forwarded = o.optInt("forwarded");
                r.failed = o.optInt("failed");
                r.total = o.optInt("total");
                // A clone that was running when the app died is no longer running.
                if ("running".equals(r.status) && (activeJob == null || activeJob.recordId != r.id)) {
                    r.status = "stopped";
                }
                list.add(r);
            }
        } catch (Throwable ignore) {
        }
        return list;
    }

    private static synchronized void upsert(Record record) {
        if (record.chatId != 0) {
            if (cloneIds == null) {
                isCloneChat(0);
            }
            if (cloneIds.add(-record.chatId)) {
                // remembered separately, so removing a clone from the list never lets other features post into its group
                java.util.HashSet<String> ids = new java.util.HashSet<>(historyPrefs().getStringSet(IDS_KEY, new java.util.HashSet<String>()));
                ids.add(String.valueOf(-record.chatId));
                historyPrefs().edit().putStringSet(IDS_KEY, ids).apply();
            }
        }
        ArrayList<Record> list = history();
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id == record.id) {
                list.set(i, record);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            list.add(0, record);
        }
        while (list.size() > HISTORY_MAX) {
            list.remove(list.size() - 1);
        }
        writeHistory(list);
    }

    private static void writeHistory(ArrayList<Record> list) {
        org.json.JSONArray array = new org.json.JSONArray();
        try {
            for (Record r : list) {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("id", String.valueOf(r.id));
                o.put("chat", String.valueOf(r.chatId));
                o.put("source", r.source);
                o.put("title", r.title);
                o.put("status", r.status);
                o.put("note", r.note == null ? "" : r.note);
                o.put("forwarded", r.forwarded);
                o.put("failed", r.failed);
                o.put("total", r.total);
                array.put(o);
            }
        } catch (Throwable ignore) {
        }
        historyPrefs().edit().putString(HISTORY_KEY, array.toString()).apply();
    }

    public static synchronized void clearHistory() {
        if (!running) {
            writeHistory(new ArrayList<>());
        }
    }

    /** Removes one finished clone from the list (the group itself stays in Telegram). The running clone cannot be removed. */
    public static synchronized void remove(long recordId) {
        if (running && activeJob != null && activeJob.recordId == recordId) {
            return;
        }
        ArrayList<Record> list = history();
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id == recordId) {
                list.remove(i);
                break;
            }
        }
        writeHistory(list);
    }

    /** Removes every finished, stopped and failed clone from the list and keeps the running one. */
    public static synchronized void clearFinished() {
        ArrayList<Record> list = history();
        for (int i = list.size() - 1; i >= 0; i--) {
            Record r = list.get(i);
            boolean active = running && activeJob != null && activeJob.recordId == r.id;
            if (!active) {
                list.remove(i);
            }
        }
        writeHistory(list);
    }

    private static String summaryOf(Result result) {
        if (result.ok) {
            return "Klon tayyor: " + result.forwarded + " ta xabar \"" + result.newTitle + "\" guruhiga o'tdi.";
        } else if (result.cancelled) {
            return "Klon to'xtatildi: " + result.forwarded + " ta xabar o'tgan edi.";
        }
        return "Klon xatosi: " + (result.error != null ? result.error : "noma'lum");
    }

    /** Opens the "Klonlangan chatlar" screen (running and finished clones in one list). */
    public static void showHistory(BaseFragment fragment) {
        if (fragment == null || fragment.getParentActivity() == null) {
            return;
        }
        fragment.presentFragment(new ParadoksClonesActivity());
    }

    // ------------------------------------------------------------------ eligibility

    /** Used by the chat menu: true for any group/channel (public or private) that allows forwarding, and for personal chats. */
    public static boolean canClone(TLRPC.Chat chat, TLRPC.User user, TLRPC.EncryptedChat encrypted) {
        if (encrypted != null) {
            return false;
        }
        if (chat != null) {
            return !chat.noforwards && !ChatObject.isMonoForum(chat);
        }
        return user != null;
    }

    public static void start(BaseFragment fragment, int account, long dialogId) {
        if (fragment == null || fragment.getParentActivity() == null) {
            return;
        }
        Context context = fragment.getParentActivity();
        if (running) {
            toast(context, "Klon qilish allaqachon davom etmoqda");
            return;
        }
        if (DialogObject.isEncryptedDialog(dialogId)) {
            toast(context, "Maxfiy chatni klon qilib bo'lmaydi");
            return;
        }
        MessagesController mc = MessagesController.getInstance(account);
        String title;
        if (dialogId < 0) {
            TLRPC.Chat chat = mc.getChat(-dialogId);
            if (chat == null) {
                toast(context, "Chat topilmadi");
                return;
            }
            if (chat.noforwards) {
                toast(context, "Bu chatda xabarlarni ulashish (forward) taqiqlangan, klon qilib bo'lmaydi");
                return;
            }
            title = chat.title != null ? chat.title : "chat";
        } else {
            TLRPC.User user = mc.getUser(dialogId);
            if (user == null) {
                toast(context, "Chat topilmadi");
                return;
            }
            String name = UserObject.getUserName(user);
            title = name != null && !name.isEmpty() ? name : "chat";
        }
        final String name = title;
        final String key = resumeKey(account, dialogId);
        final String saved = historyPrefs().getString(key, null);
        if (saved != null) {
            AlertDialog.Builder resume = new AlertDialog.Builder(context);
            resume.setTitle("Tugallanmagan klon bor");
            resume.setMessage("To'xtagan joyidan davom ettirilsinmi?");
            resume.setPositiveButton("Davom ettirish", (d, w) -> resume(fragment, account, dialogId, name, saved));
            resume.setNeutralButton("Yangidan", (d, w) -> {
                historyPrefs().edit().remove(key).apply();
                AndroidUtilities.runOnUIThread(() -> start(fragment, account, dialogId), 300);
            });
            resume.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
            fragment.showDialog(resume.create());
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle("Chatni klon qilish");
        builder.setMessage("\"" + name + "\" chatidagi xabarlar yangi maxfiy guruhga forward qilinadi: hammasi yoki faqat siz tanlagan turlar. "
                + "To'liq klon nomi: " + cloneTitle(name, "_clon") + ".\n\nKatta chatlar uchun uzoq vaqt ketishi mumkin, ilovani yopmang.");
        builder.setPositiveButton("To'liq klonlash", (d, w) -> begin(fragment, account, dialogId, name, null, "_clon", 0));
        builder.setNeutralButton("Tanlab klonlash", (d, w) -> analyze(fragment, account, dialogId, name));
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        fragment.showDialog(builder.create());
    }

    private static volatile boolean analyzing;

    private static String resumeKey(int account, long dialogId) {
        return "clone_resume_" + account + "_" + dialogId;
    }

    /** saved: target chat id, then the remaining "message:album" pairs. */
    private static void resume(BaseFragment fragment, int account, long dialogId, String title, String saved) {
        ArrayList<ParadoksCloneFilter.Item> items = new ArrayList<>();
        long target = 0;
        try {
            String[] parts = saved.split("\n");
            target = Long.parseLong(parts[0]);
            for (String pair : parts[1].split(",")) {
                String[] p = pair.split(":");
                items.add(new ParadoksCloneFilter.Item(Integer.parseInt(p[0]), Long.parseLong(p[1])));
            }
        } catch (Throwable e) {
            historyPrefs().edit().remove(resumeKey(account, dialogId)).apply();
            toast(fragment.getParentActivity(), "Saqlangan holat buzilgan, qaytadan boshlang");
            return;
        }
        begin(fragment, account, dialogId, title, items, "_clon", target);
    }

    /** Reads the history, then shows which kinds of content the chat holds. */
    private static void analyze(BaseFragment fragment, int account, long dialogId, String title) {
        Context context = fragment.getParentActivity();
        if (context == null || analyzing) {
            return;
        }
        analyzing = true;
        final Job job = new Job(account, dialogId, title, null, "_clon");
        final AlertDialog spinner = new AlertDialog(context, AlertDialog.ALERT_TYPE_SPINNER);
        spinner.setCanceledOnTouchOutside(false);
        spinner.setOnCancelListener(d -> job.cancelled.set(true));
        spinner.show();
        new Thread(() -> {
            ArrayList<ParadoksCloneFilter.Item> found = new ArrayList<>();
            String failure = null;
            try {
                TLRPC.InputPeer source = MessagesController.getInstance(account).getInputPeer(dialogId);
                if (source == null || source instanceof TLRPC.TL_inputPeerEmpty) {
                    throw new IOException("Chat topilmadi");
                }
                found = job.collect(source);
            } catch (Throwable e) {
                failure = Job.describe(e);
            }
            final ArrayList<ParadoksCloneFilter.Item> items = found;
            final String error = failure;
            AndroidUtilities.runOnUIThread(() -> {
                analyzing = false;
                spinner.dismiss();
                if (job.cancelled.get()) {
                    return;
                }
                if (error != null || items.isEmpty()) {
                    toast(context, error != null ? error : "Forward qilinadigan xabar topilmadi");
                    return;
                }
                ParadoksCloneFilter.showPicker(fragment, items,
                        (picked, suffix, target) -> begin(fragment, account, dialogId, title, picked, suffix, target));
            });
        }, "ParadoksCloneScan").start();
    }

    private static String cloneTitle(String name, String suffix) {
        if (suffix.length() > 100) {
            suffix = suffix.substring(0, 100);
        }
        if (name.length() + suffix.length() > 128) {
            name = name.substring(0, 128 - suffix.length());
        }
        return name + suffix;
    }

    // ------------------------------------------------------------------ UI

    private static void begin(BaseFragment fragment, int account, long dialogId, String title,
                              ArrayList<ParadoksCloneFilter.Item> picked, String suffix, long target) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        if (running) {
            toast(context, "Klon qilish allaqachon davom etmoqda");
            return;
        }
        running = true;
        final Job job = new Job(account, dialogId, title, picked, suffix);
        job.targetId = target;
        if (target != 0) {
            TLRPC.Chat chat = MessagesController.getInstance(account).getChat(target);
            job.newTitle = chat != null ? chat.title : job.newTitle;
        }
        activeJob = job;
        progressText = "Boshlanmoqda...";
        progressFraction = -1;
        job.saveRecord("running", null);

        job.listener = (text, fraction) -> {
            progressText = text;
            progressFraction = fraction;
        };
        job.finish = result -> AndroidUtilities.runOnUIThread(() -> {
            lastResultText = summaryOf(result);
            running = false;
            activeJob = null;
            job.saveRecord(result.ok ? "done" : result.cancelled ? "stopped" : "error", result.error);
            showResult(result);
        });

        // No window to keep open: the clone goes on in the background (a foreground service keeps it alive).
        ParadoksCloneService.start(context);
        toast(context, "Klon qilinmoqda. Fonda davom etadi, holatini Sozlamalar -> ParadoksGram -> Klonlangan chatlar da ko'rasiz.");
        Thread thread = new Thread(job, "ParadoksClone");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        thread.start();
    }

    private static void showResult(Result result) {
        BaseFragment last = LaunchActivity.getLastFragment();
        Context context = last != null ? last.getParentActivity() : null;
        String summary;
        String dialogTitle;
        if (result.ok) {
            dialogTitle = "Klon tayyor";
            summary = result.forwarded + " ta xabar \"" + result.newTitle + "\" guruhiga forward qilindi"
                    + (result.failed > 0 ? " (" + result.failed + " tasi o'tmadi)" : "") + ".";
        } else if (result.cancelled) {
            dialogTitle = "To'xtatildi";
            summary = result.newChatId != 0
                    ? result.forwarded + " ta xabar \"" + result.newTitle + "\" guruhiga o'tgan edi."
                    : "Guruh yaratilmadi.";
        } else {
            dialogTitle = "Klon xatosi";
            summary = (result.error != null ? result.error : "Noma'lum xato")
                    + (result.newChatId != 0 ? "\n\n" + result.forwarded + " ta xabar \"" + result.newTitle + "\" guruhiga o'tgan." : "");
        }
        if (context == null) {
            toast(ApplicationLoader.applicationContext, summary);
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle(dialogTitle);
        builder.setMessage(summary);
        if (result.newChatId != 0) {
            final long chatId = result.newChatId;
            builder.setPositiveButton("Ochish", (d, w) -> {
                Bundle args = new Bundle();
                args.putLong("chat_id", chatId);
                last.presentFragment(new ChatActivity(args));
            });
        }
        builder.setNegativeButton("Yopish", null);
        last.showDialog(builder.create());
    }

    private static void toast(Context context, String text) {
        if (context != null) {
            Toast.makeText(context, text, Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------------------ plumbing

    interface ProgressListener {
        void onProgress(String text, float fraction);
    }

    interface FinishListener {
        void onFinish(Result result);
    }

    static final class Result {
        boolean ok;
        boolean cancelled;
        String error;
        long newChatId;
        String newTitle;
        int forwarded;
        int failed;
    }

    /** A non-retryable error answered by Telegram. */
    private static final class ApiException extends IOException {
        final String text;

        ApiException(String text) {
            super(text);
            this.text = text != null ? text : "";
        }
    }

    private static final class Job implements Runnable {
        final int account;
        final long dialogId;
        final String sourceTitle;
        String newTitle;
        /** Existing group to forward into; 0 creates a new one. */
        long targetId;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final SecureRandom random = new SecureRandom();
        ProgressListener listener;
        FinishListener finish;

        final long recordId = System.currentTimeMillis();
        long newChatId;
        int forwarded;
        int failed;
        int total;

        void saveRecord(String status, String note) {
            Record r = new Record();
            r.id = recordId;
            r.chatId = newChatId;
            r.source = sourceTitle;
            r.title = newTitle;
            r.status = status;
            r.note = note == null ? "" : note;
            r.forwarded = forwarded;
            r.failed = failed;
            r.total = total;
            upsert(r);
        }

        /** Messages chosen in the picker; null for a full clone. */
        final ArrayList<ParadoksCloneFilter.Item> preset;

        Job(int account, long dialogId, String sourceTitle, ArrayList<ParadoksCloneFilter.Item> preset, String suffix) {
            this.preset = preset;
            this.account = account;
            this.dialogId = dialogId;
            this.sourceTitle = sourceTitle;
            this.newTitle = cloneTitle(sourceTitle, suffix);
        }

        void progress(String text, float fraction) {
            if (listener != null) {
                listener.onProgress(text, fraction);
            }
        }

        @Override
        public void run() {
            Result result = new Result();
            try {
                execute();
                result.cancelled = cancelled.get();
                result.ok = !result.cancelled;
            } catch (Throwable e) {
                result.ok = false;
                result.error = describe(e);
            }
            result.newChatId = targetId != 0 ? targetId : newChatId;
            result.newTitle = newTitle;
            result.forwarded = forwarded;
            result.failed = failed;
            if (finish != null) {
                finish.onFinish(result);
            }
        }

        private static String describe(Throwable e) {
            if (e instanceof ApiException) {
                String t = ((ApiException) e).text;
                if (t.contains("CHAT_FORWARDS_RESTRICTED")) {
                    return "Bu chatda forward qilish cheklangan.";
                }
                if (t.contains("CHANNELS_TOO_MUCH")) {
                    return "Guruhlar/kanallar chegarasiga yetgansiz, yangi guruh ochib bo'lmaydi.";
                }
                return "Telegram xatosi: " + t;
            }
            return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        }

        private void execute() throws Exception {
            TLRPC.InputPeer source = MessagesController.getInstance(account).getInputPeer(dialogId);
            if (source == null || source instanceof TLRPC.TL_inputPeerEmpty) {
                throw new IOException("Chat topilmadi");
            }

            // 1. every forwardable message id of the source chat
            ArrayList<ParadoksCloneFilter.Item> items = preset != null ? preset : collect(source);
            if (cancelled.get()) {
                return;
            }
            if (items.isEmpty()) {
                throw new IOException("Forward qilinadigan xabar topilmadi");
            }

            // 2. an existing group, or a new private supergroup
            TLRPC.InputPeer target;
            if (targetId != 0) {
                target = MessagesController.getInstance(account).getInputPeer(-targetId);
                if (target == null || target instanceof TLRPC.TL_inputPeerEmpty) {
                    throw new IOException("Guruh topilmadi");
                }
            } else {
            progress("Yangi guruh yaratilmoqda...", -1);
            TLRPC.TL_channels_createChannel create = new TLRPC.TL_channels_createChannel();
            create.megagroup = true;
            create.title = newTitle;
            String date = new java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", java.util.Locale.US).format(new java.util.Date());
            String suffix = "\nKlon qilingan sana: " + date;
            String base = "Klon: " + sourceTitle;
            if (base.length() + suffix.length() > 255) {
                base = base.substring(0, 255 - suffix.length());
            }
            create.about = base + suffix;
            TLObject created = call(create);
            if (created == null) {
                return;
            }
            if (!(created instanceof TLRPC.Updates)) {
                throw new IOException("Guruh yaratilmadi");
            }
            TLRPC.Updates updates = (TLRPC.Updates) created;
            TLRPC.Chat newChat = null;
            for (TLRPC.Chat c : updates.chats) {
                if (c != null && c.access_hash != 0) {
                    newChat = c;
                    break;
                }
            }
            if (newChat == null) {
                throw new IOException("Yangi guruh ma'lumoti olinmadi");
            }
            newChatId = newChat.id;
            saveRecord("running", null);
            MessagesController.getInstance(account).processUpdates(updates, false);
            TLRPC.TL_inputPeerChannel created_peer = new TLRPC.TL_inputPeerChannel();
            created_peer.channel_id = newChat.id;
            created_peer.access_hash = newChat.access_hash;
            target = created_peer;
            }

            // 3. forward in chunks of up to 100, never splitting an album
            int total = items.size();
            this.total = total;
            int index = 0;
            saveRemaining(items, 0);
            while (index < total && !cancelled.get()) {
                int end = Math.min(index + FORWARD_CHUNK, total);
                while (end < total && end - 1 > index && items.get(end - 1).groupedId != 0 && items.get(end - 1).groupedId == items.get(end).groupedId) {
                    end--;
                }
                TLRPC.TL_messages_forwardMessages req = new TLRPC.TL_messages_forwardMessages();
                req.from_peer = source;
                req.to_peer = target;
                for (int i = index; i < end; i++) {
                    req.id.add(items.get(i).id);
                    req.random_id.add(random.nextLong());
                }
                int count = end - index;
                try {
                    TLObject response = call(req);
                    if (response == null) {
                        return; // cancelled
                    }
                    forwarded += count;
                } catch (ApiException e) {
                    if (e.text.contains("MESSAGE_ID_INVALID") || e.text.contains("MESSAGE_IDS_EMPTY")) {
                        failed += count; // deleted in the meantime: skip this chunk
                    } else {
                        throw e;
                    }
                }
                index = end;
                saveRemaining(items, index);
                saveRecord("running", null);
                progress("Forward qilinmoqda: " + (forwarded + failed) + " / " + total + " (" + ((forwarded + failed) * 100 / total) + "%)", (forwarded + failed) / (float) total);
                Thread.sleep(CHUNK_PAUSE_MS);
            }
        }

        /** Remembers what is left, so a stopped, failed or killed clone can go on. */
        private void saveRemaining(ArrayList<ParadoksCloneFilter.Item> items, int from) {
            String key = resumeKey(account, dialogId);
            if (from >= items.size()) {
                historyPrefs().edit().remove(key).apply();
                return;
            }
            StringBuilder s = new StringBuilder().append(targetId != 0 ? targetId : newChatId).append('\n');
            for (int i = from; i < items.size(); i++) {
                s.append(items.get(i).id).append(':').append(items.get(i).groupedId).append(',');
            }
            historyPrefs().edit().putString(key, s.toString()).apply();
        }

        /** Reads the whole history page by page and returns the forwardable messages, oldest first. */
        private ArrayList<ParadoksCloneFilter.Item> collect(TLRPC.InputPeer source) throws Exception {
            ArrayList<ParadoksCloneFilter.Item> items = new ArrayList<>();
            int offsetId = 0;
            int seen = 0;
            while (!cancelled.get()) {
                TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
                req.peer = source;
                req.offset_id = offsetId;
                req.limit = PAGE_LIMIT;
                TLObject response = call(req);
                if (response == null) {
                    break;
                }
                if (!(response instanceof TLRPC.messages_Messages)) {
                    throw new IOException("Xabarlarni o'qib bo'lmadi");
                }
                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                if (res.messages.isEmpty()) {
                    break;
                }
                int minId = Integer.MAX_VALUE;
                for (TLRPC.Message m : res.messages) {
                    if (m == null) {
                        continue;
                    }
                    if (m.id < minId) {
                        minId = m.id;
                    }
                    if (m instanceof TLRPC.TL_messageEmpty || m instanceof TLRPC.TL_messageService || m.noforwards) {
                        continue;
                    }
                    items.add(ParadoksCloneFilter.itemOf(m));
                }
                seen += res.messages.size();
                if (minId == Integer.MAX_VALUE || (offsetId != 0 && minId >= offsetId)) {
                    break;
                }
                offsetId = minId;
                progress("Xabarlar o'qilmoqda: " + seen + (res.count > seen ? " / " + res.count : ""),
                        res.count > 0 ? Math.min(1f, seen / (float) res.count) : -1);
                Thread.sleep(0);
            }
            Collections.sort(items, (a, b) -> Integer.compare(a.id, b.id));
            return items;
        }

        /**
         * Sends a request and waits for the answer. Waits out FLOOD_WAIT, retries network problems,
         * throws ApiException for errors that retrying cannot fix. Returns null when cancelled.
         */
        private TLObject call(TLObject req) throws Exception {
            for (int attempt = 0; attempt < 8 && !cancelled.get(); attempt++) {
                final Object[] result = new Object[2];
                final CountDownLatch latch = new CountDownLatch(1);
                ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
                    result[0] = response;
                    result[1] = error;
                    latch.countDown();
                });
                while (!latch.await(500, TimeUnit.MILLISECONDS)) {
                    if (cancelled.get()) {
                        return null;
                    }
                }
                TLRPC.TL_error error = (TLRPC.TL_error) result[1];
                if (error == null && result[0] instanceof TLObject) {
                    return (TLObject) result[0];
                }
                int waitSeconds = 2;
                if (error != null && error.text != null && error.text.startsWith("FLOOD_WAIT_")) {
                    try {
                        waitSeconds = Integer.parseInt(error.text.substring("FLOOD_WAIT_".length())) + 1;
                    } catch (Throwable ignore) {
                        waitSeconds = 30;
                    }
                    waitSeconds = Math.min(waitSeconds, 600);
                } else if (error != null && (error.code == 400 || error.code == 403 || error.code == 406)) {
                    throw new ApiException(error.text);
                }
                for (int s = waitSeconds; s > 0 && !cancelled.get(); s--) {
                    progress("Telegram kutishni so'radi: " + s + " s", -1);
                    Thread.sleep(1000);
                }
            }
            if (cancelled.get()) {
                return null;
            }
            throw new IOException("Telegram bilan aloqa yo'q (internetni tekshiring)");
        }
    }

    private ParadoksClone() {
    }
}
