package uz.paradoks.gram;

import android.content.Context;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;

import java.util.ArrayList;
import java.util.Arrays;

/**
 * ".info": shu akkaunt ko'ra oladigan sonlar — shaxsiy chat va umumiy guruhlar bo'yicha.
 * messages.search ning faqat "count" qiymati olinadi: xabarlar yuklanmaydi va saqlanmaydi.
 */
public final class ParadoksUserCard {

    private static final int MAX_CHATS = 30;
    private static final int DELAY_MS = 120;
    private static final String[] LABELS = {"jami", "rasm", "video", "fayl", "ovozli", "dumaloq", "musiqa", "GIF"};

    private static final class Row {
        String title;
        TLRPC.InputPeer peer;
        boolean onlyUser; // false: shaxsiy chat, ikkala tomon birga sanaladi
        final int[] counts = new int[LABELS.length];

        Row(String title, TLRPC.InputPeer peer, boolean onlyUser) {
            this.title = title;
            this.peer = peer;
            this.onlyUser = onlyUser;
            Arrays.fill(counts, -1);
        }
    }

    private static final class Job {
        BaseFragment fragment;
        int account;
        TLRPC.User user;
        TLRPC.InputPeer from;
        AlertDialog progress;
        final ArrayList<Row> rows = new ArrayList<>();
        boolean cancelled;
        String note = "";
    }

    private ParadoksUserCard() {
    }

    public static void show(BaseFragment fragment, int account, TLRPC.User user) {
        if (fragment == null || fragment.getParentActivity() == null || user == null) {
            return;
        }
        final MessagesController mc = MessagesController.getInstance(account);
        final Job job = new Job();
        job.fragment = fragment;
        job.account = account;
        job.user = user;
        job.from = MessagesController.getInputPeer(user);
        job.progress = new AlertDialog(fragment.getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        job.progress.setCanCancel(true);
        job.progress.setOnCancelListener(d -> job.cancelled = true);
        job.progress.show();
        job.rows.add(new Row("Shaxsiy chat (ikkala tomon)", job.from, false));

        TLRPC.TL_messages_getCommonChats req = new TLRPC.TL_messages_getCommonChats();
        req.user_id = mc.getInputUser(user);
        req.limit = 100;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (response instanceof TLRPC.messages_Chats) {
                ArrayList<TLRPC.Chat> chats = ((TLRPC.messages_Chats) response).chats;
                mc.putChats(chats, false);
                for (int i = 0; i < chats.size() && i < MAX_CHATS; i++) {
                    job.rows.add(new Row(chats.get(i).title, MessagesController.getInputPeer(chats.get(i)), true));
                }
                if (chats.size() > MAX_CHATS) {
                    job.note = "Faqat birinchi " + MAX_CHATS + " ta guruh sanaldi.";
                }
            } else {
                job.note = "Umumiy guruhlar ro'yxati olinmadi.";
            }
            next(job, 0);
        }));
    }

    private static TLRPC.MessagesFilter filter(int i) {
        switch (i) {
            case 1: return new TLRPC.TL_inputMessagesFilterPhotos();
            case 2: return new TLRPC.TL_inputMessagesFilterVideo();
            case 3: return new TLRPC.TL_inputMessagesFilterDocument();
            case 4: return new TLRPC.TL_inputMessagesFilterVoice();
            case 5: return new TLRPC.TL_inputMessagesFilterRoundVideo();
            case 6: return new TLRPC.TL_inputMessagesFilterMusic();
            case 7: return new TLRPC.TL_inputMessagesFilterGif();
            default: return new TLRPC.TL_inputMessagesFilterEmpty();
        }
    }

    /** So'rovlar ketma-ket yuboriladi, flood cheklovga tushmaslik uchun. */
    private static void next(Job job, int step) {
        if (job.cancelled) {
            return;
        }
        if (step >= job.rows.size() * LABELS.length) {
            finish(job);
            return;
        }
        final Row row = job.rows.get(step / LABELS.length);
        final int kind = step % LABELS.length;
        TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
        req.peer = row.peer;
        req.q = "";
        req.limit = 1;
        req.filter = filter(kind);
        if (row.onlyUser) {
            req.from_id = job.from;
            req.flags |= 1;
        }
        ConnectionsManager.getInstance(job.account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (response instanceof TLRPC.messages_Messages) {
                TLRPC.messages_Messages res = (TLRPC.messages_Messages) response;
                row.counts[kind] = Math.max(res.count, res.messages.size());
            } else if (error != null && error.text != null && error.text.startsWith("FLOOD")) {
                job.note = "Telegram so'rovlarni vaqtincha chekladi, natija to'liq emas.";
                finish(job);
                return;
            }
            AndroidUtilities.runOnUIThread(() -> next(job, step + 1), DELAY_MS);
        }));
    }

    private static void finish(Job job) {
        try {
            job.progress.dismiss();
        } catch (Throwable ignore) {
        }
        final Context context = job.fragment.getParentActivity();
        if (context == null || job.cancelled) {
            return;
        }
        final String username = UserObject.getPublicUsername(job.user);
        StringBuilder sb = new StringBuilder();
        sb.append("ID: ").append(job.user.id).append('\n');
        sb.append("Ism: ").append(UserObject.getUserName(job.user)).append('\n');
        sb.append("Username: ").append(username == null ? "yo'q" : "@" + username).append('\n');

        final int[] total = new int[LABELS.length];
        final StringBuilder chats = new StringBuilder();
        for (Row row : job.rows) {
            chats.append('\n').append(row.title).append('\n').append(line(row.counts)).append('\n');
            if (row.onlyUser) {
                for (int i = 0; i < total.length; i++) {
                    total[i] += Math.max(0, row.counts[i]);
                }
            }
        }
        sb.append("\nGuruhlarda uning jami (").append(job.rows.size() - 1).append(" ta):\n").append(line(total)).append('\n');
        sb.append(chats);
        if (!job.note.isEmpty()) {
            sb.append('\n').append(job.note);
        }
        final String text = sb.toString().trim();
        new AlertDialog.Builder(context)
                .setTitle("Foydalanuvchi kartasi")
                .setMessage(text)
                .setPositiveButton("Nusxa olish", (d, w) -> AndroidUtilities.addToClipboard(text))
                .setNegativeButton("Yopish", null)
                .show();
    }

    /** "matn va boshqa" = jami minus media turlari (Telegram'da faqat matn uchun alohida filtr yo'q). */
    private static String line(int[] c) {
        StringBuilder sb = new StringBuilder();
        int media = 0;
        boolean complete = c[0] >= 0;
        for (int i = 0; i < c.length; i++) {
            sb.append(LABELS[i]).append(": ").append(c[i] < 0 ? "—" : String.valueOf(c[i]));
            if (i < c.length - 1) {
                sb.append(", ");
            }
            if (i > 0) {
                complete &= c[i] >= 0;
                media += Math.max(0, c[i]);
            }
        }
        if (complete) {
            sb.append(", matn va boshqa: ").append(Math.max(0, c[0] - media));
        }
        return sb.toString();
    }
}
