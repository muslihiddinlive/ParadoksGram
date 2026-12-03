package uz.paradoks.gram;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.view.Gravity;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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
        message.setText("ParadoksGram'ni tez va barqaror qilish uchun xato va ulanish muammolarini"
                + " aniq ko'rishimiz kerak.\n\n"
                + "Nima yuboriladi: shu qurilmada yangi hisobga kirilganda, ilova kutilmaganda"
                + " yopilganda yoki ulanish/yuklashda muammo chiqqanda dasturchiga qurilma, vaqt va"
                + " akkaunt ma'lumotlari (ID, ism, username, telefon) avtomatik yuboriladi."
                + " Yangi kirish haqida dasturchiga xabar ham boradi.\n\n"
                + "Nima hech qachon yuborilmaydi: xabar matnlari va chat nomlari.\n\n"
                + "Sizga foydasi: hisobotda muammoning aniq sababi ko'rinadi (masalan, fayl nega sekin"
                + " yuklangani), shuning uchun xatolar taxmin bilan emas, aniq topilib, keyingi"
                + " yangilanishlarda tezroq tuzatiladi. Ruxsat bermasangiz, sizning qurilmangizdagi"
                + " muammolar bizga ko'rinmaydi va ularni tuzatish qiyinlashadi.\n\n"
                + "Buni istalgan vaqtda Sozlamalar > Qo'shimcha > Diagnostika bo'limida o'chirib"
                + " qo'yishingiz mumkin.");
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
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(layout);
        builder.setView(scroll);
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
