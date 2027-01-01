package uz.paradoks.gram;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.view.View;

import org.telegram.messenger.LiteMode;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.chat.ChatInputViewsContainer;

import java.util.Arrays;
import java.util.Calendar;
import java.util.Random;

/** Chat snow: small flakes fall from the top and settle on the compose bubble. */
public class ParadoksSnowView extends View {

    private static final int FLAKES = 90;

    private final ChatInputViewsContainer input;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final Random random = new Random();
    private final float[] x = new float[FLAKES];
    private final float[] y = new float[FLAKES];
    private final float[] r = new float[FLAKES];
    private final float[] speed = new float[FLAKES];
    private final float[] phase = new float[FLAKES];
    private float[] pile = new float[0];
    private long last;
    private boolean seeded;

    public ParadoksSnowView(Context context, ChatInputViewsContainer input) {
        super(context);
        this.input = input;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    public static boolean inSeason() {
        int month = Calendar.getInstance().get(Calendar.MONTH);
        return month == Calendar.DECEMBER || month == Calendar.JANUARY || month == Calendar.FEBRUARY;
    }

    private void respawn(int i, float above) {
        r[i] = dp(1) * (0.7f + random.nextFloat() * 1.1f);
        x[i] = random.nextFloat() * getWidth();
        y[i] = -r[i] - random.nextFloat() * above;
        speed[i] = dp(1) * (28 + random.nextFloat() * 40);
        phase[i] = random.nextFloat() * 6.28f;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        final int width = getWidth(), height = getHeight();
        if (width <= 0 || height <= 0 || !LiteMode.isEnabled(LiteMode.FLAG_CHAT_BACKGROUND)) {
            return;
        }
        if (!seeded) {
            seeded = true;
            // Everything starts above the screen, so the snow arrives gradually.
            for (int i = 0; i < FLAKES; i++) {
                respawn(i, height);
            }
        }
        final int column = Math.max(1, dp(4));
        // Stay clear of the rounded corners of the bubble.
        final int from = dp(22) / column, to = Math.max(from, (width - dp(22)) / column);
        if (pile.length != to + 1) {
            pile = new float[to + 1];
        }
        final boolean hasInput = input.getVisibility() == VISIBLE && input.getAlpha() > 0.9f;
        final float top = input.getY() - getY() + input.getInputBubbleTop();

        final long now = SystemClock.uptimeMillis();
        final float dt = last == 0 ? 0 : Math.min(50, now - last) / 1000f;
        last = now;

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Theme.isCurrentThemeDark() ? 0xffbcd4f0 : 0xff6f95c2);
        for (int i = 0; i < FLAKES; i++) {
            phase[i] += dt * 1.3f;
            x[i] += (float) Math.sin(phase[i]) * dp(10) * dt;
            y[i] += speed[i] * dt;
            final int c = (int) (x[i] / column);
            if (hasInput && c >= from && c <= to && y[i] + r[i] >= top - pile[c] && y[i] < top + dp(4)) {
                final float add = r[i] * 0.5f;
                for (int n = Math.max(from, c - 1); n <= Math.min(to, c + 1); n++) {
                    pile[n] = Math.min(dp(8), pile[n] + (n == c ? add : add * 0.4f));
                }
                respawn(i, dp(40));
            } else if (y[i] - r[i] > height) {
                respawn(i, dp(40));
            }
            canvas.drawCircle(x[i], y[i], r[i], paint);
        }

        if (hasInput) {
            // Soften needles into mounds.
            for (int c = from; c < to; c++) {
                final float move = (pile[c] - pile[c + 1]) * 0.15f;
                pile[c] -= move;
                pile[c + 1] += move;
            }
            path.rewind();
            path.moveTo(from * column, top);
            for (int c = from; c <= to; c++) {
                path.lineTo(c * column + column / 2f, top - pile[c]);
            }
            path.lineTo((to + 1) * column, top);
            path.close();
            canvas.drawPath(path, paint);
        } else {
            Arrays.fill(pile, 0);
        }
        postInvalidateOnAnimation();
    }
}
