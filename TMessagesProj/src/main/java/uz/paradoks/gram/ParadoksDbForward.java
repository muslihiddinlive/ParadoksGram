package uz.paradoks.gram;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;

/**
 * "Deleted media database": every incoming photo/video/file (from private chats and groups) is
 * forwarded silently to the chat the user picked, so a copy exists even if the sender deletes it.
 *
 * Safety rules: own messages, the database chat itself (prevents forward loops), secret chats,
 * channels, view-once media, stickers and chats with forwarding disabled are never forwarded.
 * Forwards are sent one by one with a pause so Telegram flood limits are not hit.
 */
final class ParadoksDbForward {

    private static final int MAX_QUEUE = 100;
    private static final int MAX_SEEN = 500;
    private static final long INTERVAL_MS = 1500;

    private static final class Pending {
        final int account;
        final MessageObject object;
        final long srcDialog;
        final int srcMid;
        final int srcDate;
        // BUG FIX (#7): matchEcho() ilgari FAQAT srcDate (soniya aniqlikdagi
        // fwd_from.date) bo'yicha moslashtirardi - agar bir soniya ichida
        // IKKI XIL chatdan media forward qilinsa, ular bir-biriga
        // ALMASHTIRILISHI mumkin edi. Asl xabarning yuboruvchisi ham
        // ikkinchi mezon sifatida saqlanadi.
        final long srcFrom;

        Pending(int account, MessageObject object) {
            this.account = account;
            this.object = object;
            this.srcDialog = object.getDialogId();
            this.srcMid = object.getId();
            this.srcDate = object.messageOwner != null ? object.messageOwner.date : 0;
            this.srcFrom = (object.messageOwner != null)
                    ? DialogObject.getPeerDialogId(object.messageOwner.from_id)
                    : 0;
        }
    }

    private static final ArrayDeque<Pending> queue = new ArrayDeque<>();
    private static final LinkedHashSet<String> seen = new LinkedHashSet<>();
    private static boolean draining;
    /** Forwards sent but whose local echo has not been matched yet. */
    private static final ArrayList<Pending> awaiting = new ArrayList<>();
    /** Local (temporary) message id in the database chat to the source it was forwarded from. */
    private static final java.util.HashMap<String, Pending> temp = new java.util.HashMap<>();

    /** Plain-text notices (e.g. "message was edited") queued the same way, same flood pacing. */
    private static final class TextPending {
        final int account;
        final String text;

        TextPending(int account, String text) {
            this.account = account;
            this.text = text;
        }
    }

    private static final ArrayDeque<TextPending> textQueue = new ArrayDeque<>();

    /**
     * Queues a plain text message to the same "bitta chat" the media backup forwards to
     * (used by ParadoksEdits for pre-edit text). Sent with the same pacing/queue as media
     * forwards, so it never floods on its own and needs no separate server connection -
     * this is the on-device model, exactly like media forwarding.
     */
    static void enqueueText(int account, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        AndroidUtilities.runOnUIThread(() -> {
            long target = ParadoksConfig.dbTarget(account);
            if (target == 0 || !UserConfig.getInstance(account).isClientActivated()) {
                return;
            }
            textQueue.add(new TextPending(account, text));
            if (textQueue.size() > MAX_QUEUE) {
                textQueue.poll();
            }
            if (!draining) {
                draining = true;
                AndroidUtilities.runOnUIThread(ParadoksDbForward::drain, 500);
            }
        });
    }

    private ParadoksDbForward() {
    }

    @SuppressWarnings("unchecked")
    static final NotificationCenter.NotificationCenterDelegate OBSERVER = (id, account, args) -> {
        try {
            if (id != NotificationCenter.didReceiveNewMessages || args == null || args.length < 3) {
                return;
            }
            long target = ParadoksConfig.dbTarget(account);
            if (target == 0 || !UserConfig.getInstance(account).isClientActivated()) {
                return;
            }
            if (Boolean.TRUE.equals(args[2])) { // scheduled messages
                return;
            }
            ArrayList<MessageObject> list = new ArrayList<>((ArrayList<MessageObject>) args[1]);
            if (args[0] instanceof Number && ((Number) args[0]).longValue() == target) {
                matchEcho(account, list);
            }
            for (MessageObject object : list) {
                if (eligible(object, target)) {
                    enqueue(account, object);
                }
            }
            if ((!queue.isEmpty() || !textQueue.isEmpty()) && !draining) {
                draining = true;
                AndroidUtilities.runOnUIThread(ParadoksDbForward::drain, 500);
            }
        } catch (Throwable ignore) {
        }
    };

    /** Our own forwards appear in the database chat first with a temporary id: pair them with their source. */
    private static void matchEcho(int account, ArrayList<MessageObject> list) {
        for (MessageObject object : list) {
            TLRPC.Message m = object.messageOwner;
            if (m == null || !m.out || m.id >= 0 || m.fwd_from == null) {
                continue;
            }
            // BUG FIX (#7): endi sana bilan birga asl yuboruvchi ham
            // solishtiriladi - ikkita boshqa chatdan bir xil soniyada kelgan
            // media endi bir-biriga almashtirilmaydi.
            final long fromDialogId = DialogObject.getPeerDialogId(m.fwd_from.from_id);
            for (int i = 0; i < awaiting.size(); i++) {
                Pending p = awaiting.get(i);
                if (p.account == account
                        && p.srcDate == m.fwd_from.date
                        && p.srcFrom == fromDialogId) {
                    awaiting.remove(i);
                    temp.put(account + "_" + m.id, p);
                    break;
                }
            }
        }
    }

    /** When the server confirms the forward we learn the real message id of the copy. */
    static final NotificationCenter.NotificationCenterDelegate SERVER_OBSERVER = (id, account, args) -> {
        try {
            if (id != NotificationCenter.messageReceivedByServer || args == null || args.length < 4 || temp.isEmpty()) {
                return;
            }
            Pending p = temp.remove(account + "_" + args[0]);
            if (p == null) {
                return;
            }
            final long peer = ((Number) args[3]).longValue();
            final int newId = ((Number) args[1]).intValue();
            ParadoksDb.async(() -> ParadoksDb.get().insertForward(account, p.srcDialog, p.srcMid, peer, newId));
        } catch (Throwable ignore) {
        }
    };

    private static boolean eligible(MessageObject object, long target) {
        TLRPC.Message m = object.messageOwner;
        if (m == null || m.out || m.id <= 0 || m.post || m.media == null) {
            return false;
        }
        long dialogId = object.getDialogId();
        if (ParadoksClone.isCloneChat(dialogId)) {
            return false; // chat clones are never touched
        }
        if (dialogId == target || DialogObject.isEncryptedDialog(dialogId)) {
            return false; // loop protection + secret chats
        }
        if (m.media.photo == null && m.media.document == null) {
            return false; // only media
        }
        if (MessageObject.isStickerMessage(m) || MessageObject.isAnimatedStickerMessage(m) || MessageObject.isSecretMedia(m)) {
            return false;
        }
        return object.canForwardMessage(); // respects "restrict saving content"
    }

    private static void enqueue(int account, MessageObject object) {
        String key = account + "_" + object.getDialogId() + "_" + object.getId();
        if (!seen.add(key)) {
            return;
        }
        if (seen.size() > MAX_SEEN) {
            Iterator<String> it = seen.iterator();
            it.next();
            it.remove();
        }
        queue.add(new Pending(account, object));
        if (queue.size() > MAX_QUEUE) {
            queue.poll();
        }
    }

    private static void drain() {
        Pending pending = queue.poll();
        if (pending != null) {
            try {
                long target = ParadoksConfig.dbTarget(pending.account);
                if (target != 0 && UserConfig.getInstance(pending.account).isClientActivated()) {
                    ArrayList<MessageObject> one = new ArrayList<>();
                    one.add(pending.object);
                    SendMessagesHelper.getInstance(pending.account).sendMessage(one, target, false, false, false, 0, 0);
                    awaiting.add(pending);
                    if (awaiting.size() > 50) {
                        awaiting.remove(0);
                    }
                }
            } catch (Throwable ignore) {
            }
            AndroidUtilities.runOnUIThread(ParadoksDbForward::drain, INTERVAL_MS);
            return;
        }
        TextPending textPending = textQueue.poll();
        if (textPending != null) {
            try {
                long target = ParadoksConfig.dbTarget(textPending.account);
                if (target != 0 && UserConfig.getInstance(textPending.account).isClientActivated()) {
                    SendMessagesHelper.getInstance(textPending.account).sendMessage(
                            SendMessagesHelper.SendMessageParams.of(textPending.text, target, null, null, null, false, null, null, null, true, 0, 0, null, false));
                }
            } catch (Throwable ignore) {
            }
            AndroidUtilities.runOnUIThread(ParadoksDbForward::drain, INTERVAL_MS);
            return;
        }
        draining = false;
    }
}
