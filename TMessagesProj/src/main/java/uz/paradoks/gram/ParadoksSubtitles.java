package uz.paradoks.gram;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.util.TypedValue;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.Components.Paint.PaintTypeface;
import org.telegram.ui.Components.Paint.Views.EditTextOutline;
import org.telegram.ui.Stories.recorder.StoryCaptions;

import java.util.List;

/** Video subtitrlarining ko'rinishi: pleyer, oldindan ko'rish va videoga chizish bir xil sozlamani oladi. */
public class ParadoksSubtitles {

    /** VideoEditedInfo.MediaEntity.subType: chizuvchi shu uslubni qo'llaydi. */
    public static final byte ENTITY_SUBTYPE = 100;

    public static final int DEFAULT_TEXT_COLOR = Color.WHITE;
    public static final int DEFAULT_BG_COLOR = Color.BLACK;
    public static final int DEFAULT_BG_ALPHA = 50;
    public static final int DEFAULT_SIZE = 16;
    public static final int DEFAULT_LEAD_MS = 700;

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("paradoks_subtitles", Context.MODE_PRIVATE);
    }

    public static int textColor() { return prefs().getInt("text_color", DEFAULT_TEXT_COLOR); }
    public static int bgColor() { return prefs().getInt("bg_color", DEFAULT_BG_COLOR); }
    /** Foizda: 0 — fonsiz. */
    public static int bgAlpha() { return prefs().getInt("bg_alpha", DEFAULT_BG_ALPHA); }
    /** dp. */
    public static int size() { return prefs().getInt("size", DEFAULT_SIZE); }
    /** PaintTypeface kaliti; bo'sh — standart qalin shrift. */
    public static String font() { return prefs().getString("font", ""); }
    public static boolean highlight() { return prefs().getBoolean("highlight", true); }
    /** 0 — matn rangida. */
    public static int highlightColor() { return prefs().getInt("highlight_color", 0); }
    public static boolean shadow() { return prefs().getBoolean("shadow", false); }
    /** Satr aytilishidan qancha oldin chiqadi, ms. */
    public static int leadMs() { return prefs().getInt("lead_ms", DEFAULT_LEAD_MS); }
    public static void setLeadMs(int v) { prefs().edit().putInt("lead_ms", v).apply(); }
    public static boolean onTop() { return prefs().getBoolean("top", false); }

    public static void setTextColor(int v) { prefs().edit().putInt("text_color", v | 0xff000000).apply(); }
    public static void setBgColor(int v) { prefs().edit().putInt("bg_color", v | 0xff000000).apply(); }
    public static void setBgAlpha(int v) { prefs().edit().putInt("bg_alpha", v).apply(); }
    public static void setSize(int v) { prefs().edit().putInt("size", v).apply(); }
    public static void setFont(String v) { prefs().edit().putString("font", v).apply(); }
    public static void setHighlight(boolean v) { prefs().edit().putBoolean("highlight", v).apply(); }
    public static void setHighlightColor(int v) { prefs().edit().putInt("highlight_color", v == 0 ? 0 : v | 0xff000000).apply(); }
    public static void setShadow(boolean v) { prefs().edit().putBoolean("shadow", v).apply(); }
    public static void setOnTop(boolean v) { prefs().edit().putBoolean("top", v).apply(); }
    public static void reset() { prefs().edit().clear().apply(); }

    /**
     * {@code i}-satr ekranga chiqadigan vaqt: aytilishidan {@link #leadMs} oldin, lekin oldingi satrning oxirgi so'zi
     * tugamasdan emas (hech qachon o'z vaqtidan kech ham emas).
     */
    public static long showFrom(List<StoryCaptions.Segment> list, int i) {
        final long start = list.get(i).start;
        long from = Math.max(0, start - leadMs());
        if (i > 0) {
            final StoryCaptions.Segment previous = list.get(i - 1);
            final int[] words = previous.words;
            final long said = words != null && words.length >= 4 ? words[words.length - 1] : previous.end;
            from = Math.max(from, said);
        }
        return Math.min(from, start);
    }

    /** {@code i}-satr ekrandan ketadigan vaqt: keyingisi chiqqanda yoki o'z oxirida. */
    public static long showUntil(List<StoryCaptions.Segment> list, int i) {
        final long end = list.get(i).end;
        return i + 1 < list.size() ? Math.min(end, showFrom(list, i + 1)) : end;
    }

    private static Typeface typeface() {
        final PaintTypeface font = PaintTypeface.find(font());
        final Typeface typeface = font == null ? null : font.getTypeface();
        return typeface != null ? typeface : AndroidUtilities.bold();
    }

    public static void apply(EditTextOutline view) {
        view.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(size()));
        view.setTypeface(typeface());
        final int alpha = bgAlpha() * 255 / 100;
        // setFrameColor matn rangini o'zi almashtiradi, shuning uchun rang undan keyin qo'yiladi
        view.setFrameColor(alpha == 0 ? 0 : (bgColor() & 0x00ffffff) | (alpha << 24));
        view.setTextColor(textColor());
        view.setTallFrame(true); // o'lchash va videoga chizish bir xil balandlikda
        view.setSpokenColor(highlightColor());
        if (shadow()) {
            view.setShadowLayer(dp(2), 0, dp(1), 0xc0000000);
        } else {
            view.setShadowLayer(0, 0, 0, 0);
        }
        view.invalidate();
    }
}
