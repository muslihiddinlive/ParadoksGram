package uz.paradoks.gram;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.Layout;
import android.text.TextPaint;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.VideoEditedInfo;
import org.telegram.messenger.VideoEncodingService;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.AnimatedFileNative;
import org.telegram.ui.Components.Paint.Views.PaintTextOptionsView;
import org.telegram.ui.Components.Paint.Views.EditTextOutline;
import org.telegram.ui.Components.voip.AnimatedFileInfo;
import org.telegram.ui.Stories.recorder.DownloadButton;
import org.telegram.ui.Stories.recorder.StoryCaptions;

import java.io.File;
import java.util.ArrayList;

/** Videoni subtitr bilan galereyaga saqlash: nutqni tanish → matnni videoga chizish → saqlash. */
public class ParadoksSubtitleExport implements NotificationCenter.NotificationCenterDelegate {

    private static final int MAX_SIDE = 1280;
    private static ParadoksSubtitleExport active;

    private final Context context;
    private final int account;
    private final File input;
    private DownloadButton.PreparingVideoToast toast;
    private StoryCaptions captions;
    private MessageObject message;
    private File output;
    private VideoEditedInfo info;
    private int width, height; // ekranda ko'rinadigan o'lcham (aylantirish hisobga olingan)
    private long durationMs;
    private boolean converting;
    private Runnable onFinished;

    /** {@code onFinished}: saved, failed or cancelled by the user (not when the viewer is closed). */
    public static boolean start(FrameLayout container, int account, File input, Runnable onFinished) {
        if (active != null) return false;
        active = new ParadoksSubtitleExport(container, account, input);
        active.onFinished = onFinished;
        active.prepare(container);
        return true;
    }

    public static boolean isRunning() {
        return active != null;
    }

    public static void cancel() {
        if (active != null) {
            active.onFinished = null;
            active.stop(true);
        }
    }

    private ParadoksSubtitleExport(FrameLayout container, int account, File input) {
        this.context = container.getContext();
        this.account = account;
        this.input = input;
    }

    private void prepare(FrameLayout container) {
        toast = new DownloadButton.PreparingVideoToast(context, "Subtitr tayyorlanmoqda…");
        toast.setOnCancelListener(() -> stop(true));
        container.addView(toast);
        try {
            info = readInfo();
        } catch (Throwable e) {
            FileLog.e(e);
        }
        if (info == null) {
            fail("Bu video formati qo'llanmaydi");
            return;
        }
        captions = new StoryCaptions(input, 0, 0, this::recognize);
        captions.setOnUnavailable(() -> fail("Videoda taniladigan nutq topilmadi"));
        if (captions.isAvailable()) {
            recognize(); // tili avval aniqlangan
        }
    }

    private VideoEditedInfo readInfo() {
        final int[] params = new int[AnimatedFileInfo.PARAM_NUM_COUNT];
        AnimatedFileNative.getVideoInfo(input.getAbsolutePath(), params, 0);
        if (params[AnimatedFileInfo.PARAM_NUM_SUPPORTED_VIDEO_CODEC] == 0) return null;
        final int w = params[AnimatedFileInfo.PARAM_NUM_WIDTH], h = params[AnimatedFileInfo.PARAM_NUM_HEIGHT];
        if (w <= 0 || h <= 0) return null;
        durationMs = params[AnimatedFileInfo.PARAM_NUM_DURATION];

        final VideoEditedInfo info = new VideoEditedInfo();
        info.startTime = -1;
        info.endTime = -1;
        info.originalPath = input.getAbsolutePath();
        info.originalWidth = w;
        info.originalHeight = h;
        final float scale = Math.min(1f, MAX_SIDE / (float) Math.max(w, h));
        info.resultWidth = Math.round(w * scale / 2) * 2;
        info.resultHeight = Math.round(h * scale / 2) * 2;
        info.rotationValue = params[AnimatedFileInfo.PARAM_NUM_ROTATION];
        info.framerate = params[AnimatedFileInfo.PARAM_NUM_FRAMERATE];
        int bitrate = MediaController.getVideoBitrate(input.getAbsolutePath());
        if (bitrate <= 0) bitrate = params[AnimatedFileInfo.PARAM_NUM_BITRATE];
        info.originalBitrate = bitrate;
        info.bitrate = Utilities.clamp(bitrate, 6_000_000, 1_500_000);
        info.originalDuration = durationMs * 1000L;
        info.estimatedDuration = durationMs;
        info.estimatedSize = Math.max(1, input.length());

        final boolean rotated = info.rotationValue == 90 || info.rotationValue == 270;
        width = rotated ? info.resultHeight : info.resultWidth;
        height = rotated ? info.resultWidth : info.resultHeight;
        return info;
    }

    /** Matn ekrandagi o'lchamda chiziladi, keyin video eniga moslab kattalashtiriladi. */
    private static int screenSide() {
        return Math.min(AndroidUtilities.displaySize.x, AndroidUtilities.displaySize.y);
    }

    private EditTextOutline createTextView() {
        final EditTextOutline view = new EditTextOutline(context);
        view.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        view.setPadding(dp(7), dp(7), dp(7), dp(7));
        view.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        view.setGravity(Gravity.CENTER);
        view.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
        view.setHorizontallyScrolling(false);
        view.setMaxLines(3);
        if (Build.VERSION.SDK_INT >= 23) view.setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE);
        ParadoksSubtitles.apply(view);
        view.setTallFrame(true);
        return view;
    }

    private void recognize() {
        if (active != this || captions == null || captions.isStarted()) return;
        final EditTextOutline view = createTextView();
        final TextPaint paint = new TextPaint(view.getPaint());
        final float lineWidth = screenSide() - dp(32) - view.getPaddingLeft() - view.getPaddingRight();
        captions.setLine(text -> paint.measureText(text, 0, text.length()), lineWidth * .96f);
        captions.start(0, 0, new StoryCaptions.Listener() {
            @Override
            public void onDownload(boolean downloading, long read, long total) {
                // nutq modeli birinchi marta yuklanmoqda
                if (downloading && total > 0 && toast != null) toast.setProgress(.1f * read / total);
            }

            @Override
            public void onSegments(ArrayList<StoryCaptions.Segment> segments, boolean done) {
                if (active != ParadoksSubtitleExport.this || converting) return;
                if (done) {
                    convert(segments);
                } else if (!segments.isEmpty() && durationMs > 0 && toast != null) {
                    toast.setProgress(.1f + .4f * Math.min(1f, segments.get(segments.size() - 1).end / (float) durationMs));
                }
            }

            @Override
            public void onFailed() {
                fail("Nutqni tanib bo'lmadi");
            }
        });
    }

    private ArrayList<VideoEditedInfo.MediaEntity> entities(ArrayList<StoryCaptions.Segment> segments) {
        final ArrayList<VideoEditedInfo.MediaEntity> out = new ArrayList<>();
        final EditTextOutline measurer = createTextView();
        final int maxWidth = screenSide() - dp(32);
        final float scale = width / (float) screenSide();
        final boolean highlight = ParadoksSubtitles.highlight(), top = ParadoksSubtitles.onTop();
        for (int i = 0; i < segments.size(); i++) {
            final StoryCaptions.Segment s = segments.get(i);
            final String text = s.text == null ? "" : s.text.toString();
            if (text.trim().isEmpty() || s.end <= s.start) continue;
            measurer.setText(text);
            measurer.measure(View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            final int w = measurer.getMeasuredWidth() + 1, h = measurer.getMeasuredHeight();
            if (w <= 1 || h <= 0) continue;

            final VideoEditedInfo.MediaEntity e = new VideoEditedInfo.MediaEntity();
            e.type = VideoEditedInfo.MediaEntity.TYPE_CAPTION;
            e.subType = ParadoksSubtitles.ENTITY_SUBTYPE;
            e.captionStart = ParadoksSubtitles.showFrom(segments, i);
            e.captionEnd = ParadoksSubtitles.showUntil(segments, i);
            e.captionWords = highlight && s.words != null ? s.words.clone() : null;
            e.text = text;
            e.color = ParadoksSubtitles.textColor();
            e.fontSize = Math.round(measurer.getTextSize());
            e.textAlign = PaintTextOptionsView.ALIGN_CENTER;
            e.viewWidth = w;
            e.viewHeight = h;
            e.width = w * scale / width;
            e.height = h * scale / height;
            e.x = (1f - e.width) / 2f;
            e.y = top ? .08f : Math.max(0f, .94f - e.height);
            e.scale = 1f;
            out.add(e);
        }
        return out;
    }

    private void convert(ArrayList<StoryCaptions.Segment> segments) {
        converting = true;
        info.mediaEntities = entities(segments);
        captions.destroy();
        captions = null;
        if (info.mediaEntities.isEmpty()) {
            fail("Videoda taniladigan nutq topilmadi");
            return;
        }
        output = AndroidUtilities.generateVideoPath();
        final TLRPC.TL_message fake = new TLRPC.TL_message();
        fake.id = 1;
        fake.attachPath = output.getAbsolutePath();
        message = new MessageObject(account, fake, (MessageObject) null, false, false);
        message.videoEditedInfo = info;
        final NotificationCenter center = NotificationCenter.getInstance(account);
        center.addObserver(this, NotificationCenter.fileNewChunkAvailable);
        center.addObserver(this, NotificationCenter.filePreparingFailed);
        MediaController.getInstance().scheduleVideoConvert(message);
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (message == null || args[0] != message) return;
        if (id == NotificationCenter.filePreparingFailed) {
            fail("Videoni tayyorlab bo'lmadi");
        } else if (id == NotificationCenter.fileNewChunkAvailable) {
            final long finalSize = (Long) args[3];
            if (toast != null) toast.setProgress(.5f + .5f * (float) args[4]);
            if (finalSize > 0) {
                VideoEncodingService.stop();
                removeObservers();
                message = null;
                final File ready = output;
                final DownloadButton.PreparingVideoToast done = toast;
                toast = null;
                output = null;
                finished();
                MediaController.saveFile(ready.getAbsolutePath(), context, 1, null, null, uri -> {
                    if (done != null) done.setDone(R.raw.ic_save_to_gallery, "Video subtitr bilan saqlandi", 3500);
                    ready.delete();
                    removeLater(done);
                }, false);
            }
        }
    }

    private void removeObservers() {
        final NotificationCenter center = NotificationCenter.getInstance(account);
        center.removeObserver(this, NotificationCenter.fileNewChunkAvailable);
        center.removeObserver(this, NotificationCenter.filePreparingFailed);
    }

    private void fail(String text) {
        if (active != this) return;
        if (toast != null) {
            toast.setDone(R.raw.error, text, 3500);
            removeLater(toast);
            toast = null; // o'zi yopiladi
        }
        stop(false);
    }

    private void stop(boolean cancelled) {
        if (captions != null) {
            captions.destroy();
            captions = null;
        }
        removeObservers();
        if (message != null) {
            if (cancelled) MediaController.getInstance().cancelVideoConvert(message);
            message = null;
        }
        if (output != null) {
            output.delete();
            output = null;
        }
        if (toast != null) {
            toast.hide();
            AndroidUtilities.removeFromParent(toast);
            toast = null;
        }
        finished();
    }

    private static void removeLater(View view) {
        if (view != null) AndroidUtilities.runOnUIThread(() -> AndroidUtilities.removeFromParent(view), 4500);
    }

    private void finished() {
        if (active != this) return;
        active = null;
        final Runnable done = onFinished;
        onFinished = null;
        if (done != null) done.run();
    }
}
