package uz.paradoks.gram;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;

/**
 * Settings → Liquid Glass va ko'rinish → "Pastki navigatsiya paneli": a horizontally scrollable strip with a tiny
 * live mockup of each of the 6 styles (tap one to pick it), and a row of colour swatches underneath (tap one to
 * change the tint). Both read/write {@link ParadoksConfig} directly and redraw themselves at once, the same way
 * {@link ParadoksGlassPreview} already does for the chat preview above it. The real Chatlar/Kontaktlar/Sozlamalar/
 * Profil bar is drawn by {@link org.telegram.ui.Components.glass.GlassTabView}, which reads the same two
 * settings, so this strip is a faithful, if pocket-sized, stand-in for it.
 */
public class ParadoksGlassNavPreview extends LinearLayout {

    private static final String[] STYLE_NAMES = {"Linza", "Neon linza", "Sakrash", "To'lqin", "Projektor", "Suzuvchi"};

    private final MiniBarCell[] cells = new MiniBarCell[STYLE_NAMES.length];
    private final Swatch[] swatches = new Swatch[ParadoksGlass.TINTS.length];

    public ParadoksGlassNavPreview(Context context) {
        super(context);
        setOrientation(VERTICAL);
        setPadding(0, AndroidUtilities.dp(8), 0, AndroidUtilities.dp(12));

        HorizontalScrollView scroll = new HorizontalScrollView(context);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.setPadding(AndroidUtilities.dp(14), 0, AndroidUtilities.dp(14), 0);
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(HORIZONTAL);
        for (int i = 0; i < STYLE_NAMES.length; i++) {
            final int index = i;
            LinearLayout column = new LinearLayout(context);
            column.setOrientation(VERTICAL);
            column.setGravity(Gravity.CENTER_HORIZONTAL);
            MiniBarCell cell = new MiniBarCell(context, index);
            cell.setOnClickListener(v -> {
                ParadoksConfig.setGlassNavStyle(index);
                refreshSelection();
            });
            cells[index] = cell;
            TextView label = new TextView(context);
            label.setText(STYLE_NAMES[index]);
            label.setTextSize(12);
            label.setGravity(Gravity.CENTER_HORIZONTAL);
            label.setPadding(0, AndroidUtilities.dp(4), 0, 0);
            column.addView(cell, new LinearLayout.LayoutParams(AndroidUtilities.dp(120), AndroidUtilities.dp(68)));
            column.addView(label, new LinearLayout.LayoutParams(AndroidUtilities.dp(116), LinearLayout.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams columnParams = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            columnParams.rightMargin = AndroidUtilities.dp(10);
            row.addView(column, columnParams);
        }
        scroll.addView(row, new android.widget.FrameLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout swatchRow = new LinearLayout(context);
        swatchRow.setOrientation(HORIZONTAL);
        swatchRow.setGravity(Gravity.CENTER_HORIZONTAL);
        swatchRow.setPadding(0, AndroidUtilities.dp(10), 0, 0);
        for (int i = 0; i < ParadoksGlass.TINTS.length; i++) {
            final int index = i;
            Swatch swatch = new Swatch(context, index);
            swatch.setOnClickListener(v -> {
                ParadoksConfig.setGlassNavTint(index);
                refreshSelection();
            });
            swatches[index] = swatch;
            LinearLayout.LayoutParams swatchParams = new LinearLayout.LayoutParams(AndroidUtilities.dp(30), AndroidUtilities.dp(30));
            swatchParams.leftMargin = swatchParams.rightMargin = AndroidUtilities.dp(6);
            swatchRow.addView(swatch, swatchParams);
        }
        addView(swatchRow, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private void refreshSelection() {
        for (MiniBarCell cell : cells) {
            cell.invalidate();
        }
        for (Swatch swatch : swatches) {
            swatch.invalidate();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        for (MiniBarCell cell : cells) {
            cell.stopLoop();
        }
    }

    /**
     * A pocket mockup of the real bar: a dark glass pill with real depth (gradient, soft shadow, a thin light
     * catch along the top), 4 beaded dots, and the chosen style's highlight behind dot 0 \u2014 itself shadowed and
     * gradient-filled rather than a single flat tint, and with a true soft blur glow for the neon look.
     */
    private static final class MiniBarCell extends View {

        private final int style;
        private final ParadoksGlass glass = new ParadoksGlass();
        private final Path path = new Path();
        private final Rect rect = new Rect();
        private final RectF bounds = new RectF();
        private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint topEdgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint selectedDotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint neonGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint tintWashPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final BlurMaskFilter dotShadowBlur;
        private final BlurMaskFilter highlightShadowBlur;

        // A free-running 0..1..0 loop (no interaction needed) so bounce/FAB/spotlight motion is visible at a
        // glance, the same idea as the real bar's own selectedFactor but looping on its own in a settings row.
        private ValueAnimator loop;
        private float phase;

        MiniBarCell(Context context, int style) {
            super(context);
            this.style = style;
            // Soft shadows and the neon glow both need a software layer to render correctly on every Android
            // version; this view is tiny, so the cost is irrelevant.
            setLayerType(LAYER_TYPE_SOFTWARE, null);
            topEdgePaint.setStyle(Paint.Style.STROKE);
            topEdgePaint.setStrokeWidth(AndroidUtilities.dpf2(1));
            topEdgePaint.setColor(0x33FFFFFF);
            dotShadowBlur = new BlurMaskFilter(AndroidUtilities.dpf2(2.5f), BlurMaskFilter.Blur.NORMAL);
            highlightShadowBlur = new BlurMaskFilter(AndroidUtilities.dpf2(5), BlurMaskFilter.Blur.NORMAL);
            dotShadowPaint.setStyle(Paint.Style.FILL);
            dotShadowPaint.setColor(0x4D000000);
            dotShadowPaint.setMaskFilter(dotShadowBlur);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(AndroidUtilities.dpf2(2));
            ringPaint.setColor(0xFF5AA7FF);
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (loop == null) {
                loop = ValueAnimator.ofFloat(0f, 1f);
                loop.setDuration(1400);
                loop.setRepeatCount(ValueAnimator.INFINITE);
                loop.setRepeatMode(ValueAnimator.RESTART);
                loop.addUpdateListener(a -> {
                    phase = (float) a.getAnimatedValue();
                    invalidate();
                });
                loop.start();
            }
        }

        void stopLoop() {
            if (loop != null) {
                loop.cancel();
                loop = null;
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            stopLoop();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w == 0 || h == 0) {
                return;
            }
            float pad = AndroidUtilities.dp(5);
            float barH = h - pad * 2 - AndroidUtilities.dp(10); // extra headroom below for the cell's own shadow
            bounds.set(pad, pad, w - pad, pad + barH);
            float radius = barH / 2f;
            path.reset();
            path.addRoundRect(bounds, radius, radius, Path.Direction.CW);

            // The pill itself: a vertical gradient (not a flat colour) plus an ambient drop shadow, so it reads
            // as a raised, lit object rather than a painted-on rectangle.
            pillPaint.setShader(new LinearGradient(0, bounds.top, 0, bounds.bottom,
                    0xFF23262E, 0xFF101217, Shader.TileMode.CLAMP));
            pillPaint.setShadowLayer(AndroidUtilities.dpf2(6), 0, AndroidUtilities.dpf2(2.5f), 0x66000000);
            canvas.drawPath(path, pillPaint);
            pillPaint.setShadowLayer(0, 0, 0, 0);
            // A thin light catch along the very top of the pill, like a real glass rim.
            canvas.save();
            canvas.clipPath(path);
            canvas.drawArc(bounds.left, bounds.top, bounds.left + radius * 2, bounds.top + radius * 2, 180, 90, false, topEdgePaint);
            canvas.drawArc(bounds.right - radius * 2, bounds.top, bounds.right, bounds.top + radius * 2, 270, 90, false, topEdgePaint);
            canvas.drawLine(bounds.left + radius, bounds.top, bounds.right - radius, bounds.top, topEdgePaint);
            canvas.restore();

            if (ParadoksConfig.glassNavStyle() == style) {
                canvas.drawPath(path, ringPaint);
            }

            int n = 4;
            float cy = bounds.centerY();
            float lift = 0f;
            if (style == 2 || style == 5) {
                lift = (float) Math.sin(Math.min(1f, phase) * Math.PI) * AndroidUtilities.dp(style == 5 ? 8 : 5);
            }
            float slot = bounds.width() / n;
            float dotR = AndroidUtilities.dpf2(4.5f);
            float selectedDotR = AndroidUtilities.dpf2(5.5f);
            for (int i = 0; i < n; i++) {
                float cx = bounds.left + slot * (i + 0.5f);
                if (i == 0) {
                    drawHighlight(canvas, cx, cy, slot, lift);
                }
                float dy = i == 0 ? cy - lift : cy;
                float r = i == 0 ? selectedDotR : dotR;
                Paint paint = i == 0 ? selectedDotPaint : dotPaint;
                // A flat, dark, blurred silhouette first (the shadow), then the real gradient-filled bead on
                // top \u2014 keeping the shadow colourless avoids a tinted "halo" bleeding past the bead's edge.
                canvas.drawCircle(cx, dy + AndroidUtilities.dpf2(1), r, dotShadowPaint);
                paint.setShader(new RadialGradient(cx - r * 0.3f, dy - r * 0.3f, r * 1.8f,
                        i == 0 ? 0xFFFFFFFF : 0xFFAEB4C2, i == 0 ? 0xFFD8DEE8 : 0xFF6B7080, Shader.TileMode.CLAMP));
                canvas.drawCircle(cx, dy, r, paint);
            }
        }

        /**
         * {@code slot} is the width available to one icon (bar width / 4): every highlight shape here is sized
         * off that, not off the bar's height, so it never grows wider than the icon it sits behind.
         */
        private void drawHighlight(Canvas canvas, float cx, float cy, float slot, float lift) {
            int tint = Math.max(0, Math.min(ParadoksGlass.TINTS.length - 1, ParadoksConfig.glassNavTint()));
            int tintColor = ParadoksGlass.TINTS[tint];
            float r = slot * 0.4f;
            switch (style) {
                case 3: { // wave
                    bounds.set(cx - r * 1.3f, cy - r, cx + r * 1.3f, cy + r);
                    path.reset();
                    path.addRoundRect(bounds, r * 0.55f, r * 0.55f, Path.Direction.CW);
                    tintWash(canvas, path, cx, cy, r * 1.3f);
                    rect.set((int) bounds.left, (int) bounds.top, (int) bounds.right, (int) bounds.bottom);
                    glass.draw(canvas, path, rect, 1f, ParadoksGlass.ROLE_OUT, 2, tint, 2, false, null);
                    break;
                }
                case 4: { // spotlight: a tinted beam from above, same tint as the swatches so it is not colour-blind
                    bounds.set(cx - r, cy - r, cx + r, cy + r);
                    path.reset();
                    path.addCircle(cx, cy, r, Path.Direction.CW);
                    tintWash(canvas, path, cx, cy, r);
                    rect.set((int) bounds.left, (int) bounds.top, (int) bounds.right, (int) bounds.bottom);
                    glass.draw(canvas, path, rect, 1f, ParadoksGlass.ROLE_IN, 2, 0, 1, false, null);
                    int beamColor = ColorUtils.setAlphaComponent(tintColor, 0xCC);
                    LinearGradient gradient = new LinearGradient(cx, cy - r - AndroidUtilities.dp(14), cx, cy - r,
                            0x00FFFFFF, beamColor, Shader.TileMode.CLAMP);
                    glowPaint.setShader(gradient);
                    glowPaint.setMaskFilter(highlightShadowBlur);
                    canvas.drawRect(cx - r, cy - r - AndroidUtilities.dp(14), cx + r, cy - r + AndroidUtilities.dp(2), glowPaint);
                    glowPaint.setMaskFilter(null);
                    glowPaint.setShader(null);
                    break;
                }
                case 5: { // floating button: a little bigger than the other circles, it is meant to pop out
                    float fr = r * 1.3f;
                    float fcy = cy - lift;
                    bounds.set(cx - fr, fcy - fr, cx + fr, fcy + fr);
                    path.reset();
                    path.addCircle(cx, fcy, fr, Path.Direction.CW);
                    neonGlowPaint.setShader(null);
                    neonGlowPaint.setStyle(Paint.Style.FILL);
                    neonGlowPaint.setColor(0x33000000);
                    neonGlowPaint.setMaskFilter(highlightShadowBlur);
                    canvas.drawCircle(cx, fcy + AndroidUtilities.dpf2(2), fr, neonGlowPaint);
                    neonGlowPaint.setMaskFilter(null);
                    tintWash(canvas, path, cx, fcy, fr);
                    rect.set((int) bounds.left, (int) bounds.top, (int) bounds.right, (int) bounds.bottom);
                    glass.draw(canvas, path, rect, 1f, ParadoksGlass.ROLE_OUT, 3, tint, 3, false, null);
                    break;
                }
                case 1: { // neon lens: a real soft blurred glow ring, not a single hard stroke
                    bounds.set(cx - r, cy - r, cx + r, cy + r);
                    path.reset();
                    path.addCircle(cx, cy, r, Path.Direction.CW);
                    neonGlowPaint.setShader(null);
                    neonGlowPaint.setStyle(Paint.Style.STROKE);
                    neonGlowPaint.setStrokeWidth(AndroidUtilities.dpf2(5));
                    neonGlowPaint.setColor(ColorUtils.setAlphaComponent(tintColor, 0xB0));
                    neonGlowPaint.setMaskFilter(highlightShadowBlur);
                    canvas.drawCircle(cx, cy, r, neonGlowPaint);
                    neonGlowPaint.setMaskFilter(null);
                    tintWash(canvas, path, cx, cy, r);
                    rect.set((int) bounds.left, (int) bounds.top, (int) bounds.right, (int) bounds.bottom);
                    glass.draw(canvas, path, rect, 1f, ParadoksGlass.ROLE_OUT, 2, tint, 3, false, null);
                    glowPaint.setShader(null);
                    glowPaint.setStyle(Paint.Style.STROKE);
                    glowPaint.setStrokeWidth(AndroidUtilities.dpf2(1.6f));
                    glowPaint.setColor(0xCCFFFFFF);
                    canvas.drawCircle(cx, cy, r, glowPaint);
                    break;
                }
                case 2: // bounce (plain lens pill; the dot itself lifts, handled above)
                case 0: // lens
                default: {
                    bounds.set(cx - r, cy - r, cx + r, cy + r);
                    path.reset();
                    path.addCircle(cx, cy, r, Path.Direction.CW);
                    tintWash(canvas, path, cx, cy, r);
                    rect.set((int) bounds.left, (int) bounds.top, (int) bounds.right, (int) bounds.bottom);
                    glass.draw(canvas, path, rect, 1f, ParadoksGlass.ROLE_OUT, 2, tint, 1, false, null);
                    break;
                }
            }
        }

        /**
         * A clearly-coloured, radially-graded wash with its own soft shadow, drawn under the glass sheen.
         * ParadoksGlass's own tint on a shape this small, over a near-black card, reads as barely-there; this is
         * what actually makes picking a different swatch below visibly change the preview, not just its rim \u2014
         * and the radial gradient plus shadow give it depth instead of a flat painted-on disc.
         */
        private void tintWash(Canvas canvas, Path shape, float cx, float cy, float r) {
            int tint = Math.max(0, Math.min(ParadoksGlass.TINTS.length - 1, ParadoksConfig.glassNavTint()));
            tintWashPaint.setShader(null);
            tintWashPaint.setStyle(Paint.Style.FILL);
            tintWashPaint.setColor(0x40000000);
            tintWashPaint.setMaskFilter(highlightShadowBlur);
            canvas.drawCircle(cx, cy + AndroidUtilities.dpf2(1.5f), r, tintWashPaint);
            tintWashPaint.setMaskFilter(null);
            if (tint == 0) {
                tintWashPaint.setColor(0x33FFFFFF);
                canvas.drawPath(shape, tintWashPaint);
                return;
            }
            int bright = ColorUtils.blendARGB(ParadoksGlass.TINTS[tint], 0xFFFFFFFF, 0.35f);
            tintWashPaint.setShader(new RadialGradient(cx - r * 0.3f, cy - r * 0.35f, r * 1.7f,
                    ColorUtils.setAlphaComponent(bright, 0xE0),
                    ColorUtils.setAlphaComponent(ParadoksGlass.TINTS[tint], 0x70),
                    Shader.TileMode.CLAMP));
            canvas.drawPath(shape, tintWashPaint);
            tintWashPaint.setShader(null);
        }
    }

    /** A single tappable colour bead: a radial-gradient, shadowed dot, with a ring around the current nav tint. */
    private static final class Swatch extends View {

        private final int index;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Swatch(Context context, int index) {
            super(context);
            this.index = index;
            setLayerType(LAYER_TYPE_SOFTWARE, null);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(AndroidUtilities.dpf2(2));
            ringPaint.setColor(0xFFFFFFFF);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float r = Math.min(cx, cy) - AndroidUtilities.dpf2(3);
            int base = ParadoksGlass.TINTS[index];
            int bright = ColorUtils.blendARGB(base, 0xFFFFFFFF, index == 0 ? 0.08f : 0.45f);
            int dark = ColorUtils.blendARGB(base, 0xFF000000, 0.25f);
            fillPaint.setShader(new RadialGradient(cx - r * 0.32f, cy - r * 0.35f, r * 1.9f, bright, dark, Shader.TileMode.CLAMP));
            fillPaint.setShadowLayer(AndroidUtilities.dpf2(3), 0, AndroidUtilities.dpf2(1.5f), 0x59000000);
            canvas.drawCircle(cx, cy, r, fillPaint);
            fillPaint.setShadowLayer(0, 0, 0, 0);
            if (index == 0) {
                ringPaint.setColor(0x33FFFFFF);
                ringPaint.setStrokeWidth(AndroidUtilities.dpf2(1.2f));
                canvas.drawCircle(cx, cy, r, ringPaint);
            }
            if (ParadoksConfig.glassNavTint() == index) {
                ringPaint.setColor(0xFFFFFFFF);
                ringPaint.setStrokeWidth(AndroidUtilities.dpf2(2));
                canvas.drawCircle(cx, cy, r + AndroidUtilities.dp(3), ringPaint);
            }
        }
    }
}
