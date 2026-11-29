package uz.paradoks.gram;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.view.Gravity;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Mandatory consent dialog shown once, right after a fresh sign-in/sign-up succeeds and before
 * the app lets the person in. They must tick the checkbox and press "Davom etish" to proceed;
 * any other way of leaving the dialog (Cancel, back button) counts as a decline. The dialog
 * cannot be dismissed by tapping outside or pressing back without choosing one of the two
 * buttons (setCancelable(false)).
 */
public final class ParadoksConsent {

    public interface Callback {
        void onResult(boolean accepted);
    }

    /** Shows the dialog. Calls callback exactly once, on the UI thread. */
    public static void show(final Activity activity, final Callback callback) {
        if (activity == null || activity.isFinishing()) {
            callback.onResult(false);
            return;
        }

        int padH = dp(activity, 24);
        int padV = dp(activity, 8);

        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(padH, padV, padH, 0);

        TextView message = new TextView(activity);
        message.setText("Ushbu hisobga shu qurilmada kirilganda, shuningdek ilova kutilmaganda"
                + " yopilganda, quyidagilar dasturchiga avtomatik yuboriladi: qurilma, vaqt va"
                + " akkaunt ma'lumotlari (ID, ism, username, telefon). Xabar matni va chat"
                + " nomlari hech qachon yuborilmaydi. Buni keyin Sozlamalar bo'limida istalgan"
                + " vaqtda o'chirib qo'yish mumkin.");
        message.setTextSize(15);
        layout.addView(message);

        final CheckBox checkBox = new CheckBox(activity);
        checkBox.setText("Roziman");
        checkBox.setChecked(false);
        LinearLayout.LayoutParams checkParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        checkParams.topMargin = dp(activity, 16);
        checkParams.gravity = Gravity.START;
        layout.addView(checkBox, checkParams);

        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle("ParadoksGram: ma'lumotlarni yuborish");
        builder.setView(layout);
        // No tap-outside, no back-button dismiss: the only way out is one of the two buttons.
        builder.setCancelable(false);
        builder.setPositiveButton("Davom etish", null); // overridden below so an unchecked tap doesn't close the dialog
        builder.setNegativeButton("Bekor qilish", null);

        final AlertDialog dialog = builder.create();
        final boolean[] resolved = {false};

        dialog.setOnShowListener(d -> {
            Button negative = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
            if (negative != null) {
                negative.setOnClickListener(v -> {
                    resolved[0] = true;
                    dialog.dismiss();
                    callback.onResult(false);
                });
            }
            Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            if (positive != null) {
                positive.setOnClickListener(v -> {
                    if (!checkBox.isChecked()) {
                        checkBox.setTextColor(Color.parseColor("#CC4444"));
                        Toast.makeText(activity, "Davom etish uchun katakchani belgilang", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    resolved[0] = true;
                    dialog.dismiss();
                    callback.onResult(true);
                });
            }
        });
        // Safety net: if the dialog ever closes some other way (e.g. the activity is torn
        // down), treat it as a decline instead of silently letting the login through.
        dialog.setOnDismissListener(d -> {
            if (!resolved[0]) {
                resolved[0] = true;
                callback.onResult(false);
            }
        });

        dialog.show();
    }

    private static int dp(Activity activity, int value) {
        float density = activity.getResources().getDisplayMetrics().density;
        return Math.round(value * density);
    }

    private ParadoksConsent() {
    }
}
