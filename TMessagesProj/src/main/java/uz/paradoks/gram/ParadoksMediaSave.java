package uz.paradoks.gram;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.text.TextUtils;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;

import java.io.File;
import java.util.ArrayList;
import java.util.Iterator;

/**
 * Saves the photos and videos picked in a profile (posts/stories, photos and videos; yours or anybody else's) to the
 * gallery, or hands them to the system share sheet. Files that are not on the phone yet are downloaded first.
 */
public final class ParadoksMediaSave {

    private static final long POLL_MS = 400;
    private static final long TIMEOUT_MS = 120_000;

    private ParadoksMediaSave() {
    }

    public static void run(BaseFragment fragment, ArrayList<MessageObject> items, boolean share) {
        if (fragment == null || fragment.getParentActivity() == null || items == null || items.isEmpty()) {
            return;
        }
        Job job = new Job(fragment, items, share);
        if (job.pending.isEmpty()) {
            toast(fragment.getParentActivity(), "Tanlanganlar ichida rasm yoki video yo'q");
            return;
        }
        job.start();
    }

    // ------------------------------------------------------------------ files

    private static File localFile(int account, MessageObject message) {
        if (message == null || message.messageOwner == null) {
            return null;
        }
        String path = message.messageOwner.attachPath;
        if (!TextUtils.isEmpty(path)) {
            File f = new File(path);
            if (f.exists() && f.length() > 0) {
                return f;
            }
        }
        File f = FileLoader.getInstance(account).getPathToMessage(message.messageOwner);
        if (f != null && f.exists() && f.length() > 0) {
            return f;
        }
        return null;
    }

    private static boolean hasMedia(MessageObject message) {
        if (message == null || message.messageOwner == null) {
            return false;
        }
        TLRPC.MessageMedia media = MessageObject.getMedia(message.messageOwner);
        return media != null && (media.document != null || media.photo != null);
    }

    private static void requestDownload(int account, MessageObject message) {
        TLRPC.MessageMedia media = MessageObject.getMedia(message.messageOwner);
        if (media == null) {
            return;
        }
        FileLoader loader = FileLoader.getInstance(account);
        if (media.document != null) {
            loader.loadFile(media.document, message, FileLoader.PRIORITY_NORMAL, 0);
        } else if (media.photo != null && media.photo.sizes != null && !media.photo.sizes.isEmpty()) {
            TLRPC.PhotoSize size = FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes, AndroidUtilities.getPhotoSize(true), false, null, true);
            if (size != null) {
                loader.loadFile(ImageLocation.getForPhoto(size, media.photo), message, null, FileLoader.PRIORITY_NORMAL, 0);
            }
        }
    }

    private static void toast(Context context, String text) {
        if (context != null) {
            Toast.makeText(context, text, Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------------------ job

    private static final class Ready {
        final File file;
        final boolean video;

        Ready(File file, boolean video) {
            this.file = file;
            this.video = video;
        }
    }

    private static final class Job implements Runnable {
        final BaseFragment fragment;
        final Context context;
        final int account;
        final boolean share;
        final ArrayList<MessageObject> pending = new ArrayList<>();
        final ArrayList<Ready> ready = new ArrayList<>();
        int failed;
        boolean requested;
        boolean cancelled;
        long startedAt;
        AlertDialog progress;

        Job(BaseFragment fragment, ArrayList<MessageObject> items, boolean share) {
            this.fragment = fragment;
            this.context = fragment.getParentActivity();
            this.account = fragment.getCurrentAccount();
            this.share = share;
            for (MessageObject item : items) {
                if (hasMedia(item)) {
                    pending.add(item);
                }
            }
        }

        void start() {
            startedAt = System.currentTimeMillis();
            progress = new AlertDialog(context, AlertDialog.ALERT_TYPE_SPINNER);
            progress.setCanCancel(true);
            progress.setOnCancelListener(d -> cancelled = true);
            progress.show();
            AndroidUtilities.runOnUIThread(this);
        }

        @Override
        public void run() {
            if (cancelled) {
                finish();
                return;
            }
            if (!requested) {
                requested = true;
                for (MessageObject message : pending) {
                    if (localFile(account, message) == null) {
                        requestDownload(account, message);
                    }
                }
            }
            for (Iterator<MessageObject> it = pending.iterator(); it.hasNext(); ) {
                MessageObject message = it.next();
                File file = localFile(account, message);
                if (file != null) {
                    ready.add(new Ready(file, message.isVideo()));
                    it.remove();
                }
            }
            if (pending.isEmpty()) {
                finish();
            } else if (System.currentTimeMillis() - startedAt > TIMEOUT_MS) {
                failed += pending.size();
                pending.clear();
                finish();
            } else {
                AndroidUtilities.runOnUIThread(this, POLL_MS);
            }
        }

        private void finish() {
            try {
                if (progress != null) {
                    progress.dismiss();
                }
            } catch (Throwable ignore) {
            }
            if (cancelled) {
                toast(context, ready.isEmpty() ? "Bekor qilindi" : "Bekor qilindi, saqlanmadi");
                return;
            }
            failed += pending.size();
            if (ready.isEmpty()) {
                toast(context, "Fayllar yuklanmadi. Internetni tekshirib, qayta urinib ko'ring");
                return;
            }
            if (share) {
                shareFiles();
            } else {
                for (Ready r : ready) {
                    MediaController.saveFile(r.file.getPath(), context, r.video ? 1 : 0, null, null);
                }
                toast(context, ready.size() + " ta fayl galereyaga saqlandi" + (failed > 0 ? " (" + failed + " tasi yuklanmadi)" : ""));
            }
        }

        private void shareFiles() {
            try {
                ArrayList<Uri> uris = new ArrayList<>();
                boolean allVideo = true;
                boolean allPhoto = true;
                for (Ready r : ready) {
                    uris.add(FileProvider.getUriForFile(context, ApplicationLoader.getApplicationId() + ".provider", r.file));
                    if (r.video) {
                        allPhoto = false;
                    } else {
                        allVideo = false;
                    }
                }
                Intent intent;
                if (uris.size() == 1) {
                    intent = new Intent(Intent.ACTION_SEND);
                    intent.putExtra(Intent.EXTRA_STREAM, uris.get(0));
                } else {
                    intent = new Intent(Intent.ACTION_SEND_MULTIPLE);
                    intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
                }
                intent.setType(allPhoto ? "image/*" : allVideo ? "video/*" : "*/*");
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                context.startActivity(Intent.createChooser(intent, "Ulashish"));
                if (failed > 0) {
                    toast(context, failed + " ta fayl yuklanmadi, qolganlari ulashilmoqda");
                }
            } catch (Throwable e) {
                toast(context, "Ulashib bo'lmadi: " + e.getMessage());
            }
        }
    }
}
