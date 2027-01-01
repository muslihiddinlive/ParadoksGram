package uz.paradoks.gram;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.Window;
import android.view.WindowManager;

import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LiteMode;

/** Per-section Liquid Glass switches. All of them also need the main Liquid Glass switch. */
public final class ParadoksGlassSections {

    public static final String MENUS = "menus";
    public static final String SIDE_MENU = "side_menu";

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("paradoks_glass_sections", Context.MODE_PRIVATE);
    }

    public static boolean isOn(String section) {
        // menus, dialogs and sheets were already glass before this switch existed, so they stay on by default
        return prefs().getBoolean(section, MENUS.equals(section));
    }

    public static void set(String section, boolean on) {
        prefs().edit().putBoolean(section, on).apply();
    }

    public static boolean active(String section) {
        return LiteMode.isEnabledSetting(LiteMode.FLAG_LIQUID_GLASS) && isOn(section);
    }

    /** Translucent surface with a light rim; more opaque when the system cannot blur, so text stays readable. */
    public static GradientDrawable surface(int baseColor) {
        boolean light = !org.telegram.ui.ActionBar.Theme.isCurrentThemeDark();
        if (light) {
            // white glass over a white screen is invisible, so light themes get a blue tint
            baseColor = ColorUtils.blendARGB(baseColor, 0xFF5AA7FF, 0.18f);
        }
        GradientDrawable d = new GradientDrawable();
        int alpha = ParadoksSurfaceGlass.canBlur() ? (light ? 0xA8 : 0xB8) : 0xE6;
        d.setColor(ColorUtils.setAlphaComponent(baseColor, alpha));
        d.setStroke(Math.max(1, AndroidUtilities.dp(1)), light ? 0x805AA7FF : 0x40FFFFFF);
        return d;
    }

    public static void blurBehind(Window window) {
        if (window == null || !ParadoksSurfaceGlass.canBlur() || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return;
        }
        WindowManager.LayoutParams params = window.getAttributes();
        params.flags |= WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
        params.setBlurBehindRadius(AndroidUtilities.dp(20));
        window.setAttributes(params);
    }
}
