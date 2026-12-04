package uz.paradoks.gram;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * The choice made with the checkbox at the bottom of the sign-in screen ("Men ParadoksGram siyosatiga
 * rozilik bildiraman"). It is ticked by default and never blocks signing in: the person can untick it,
 * and then no reports are sent. The "Tafsilotlar" link opens {@link #showPolicy(Activity)}, a separate
 * page that says exactly what is sent and what is not.
 */
public final class ParadoksConsent {

    private static boolean agreed = true; // Ticked by default, see the sign-in screen.

    private ParadoksConsent() {
    }

    public static boolean agreed() {
        return agreed;
    }

    public static void setAgreed(boolean value) {
        agreed = value;
    }

    /** Details page opened by "Tafsilotlar". */
    public static void showPolicy(final Activity activity) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(activity, 20);
        layout.setPadding(pad, dp(activity, 8), pad, 0);

        String[] paragraphs = {
                "Nima uchun? Ilova xato qilsa yoki fayl sekin yuklansa, sababini taxmin qilmasdan aniq ko'rish uchun."
                        + " Bu muammolarni keyingi yangilanishlarda tezroq tuzatishga yordam beradi. Rozilik bermasangiz ham"
                        + " ilovadan to'liq foydalanasiz, faqat sizning qurilmangizdagi muammolar bizga ko'rinmaydi.",
                "Qachon yuboriladi? Yangi hisobga kirganingizda, ilova kutilmaganda yopilganda, ulanish yoki yuklashda"
                        + " muammo chiqqanda.",
                "1. Profilingizdan aynan 5 ta ma'lumot: ID raqamingiz, ismingiz, familiyangiz, username, telefon raqamingiz.",
                "2. Texnik ma'lumotlar (profilga aloqasi yo'q): qurilma va tizim nomi, ilova versiyasi, vaqt, til va"
                        + " mintaqa, proxy yoqilganmi, xatoning tavsifi va ilovaning texnik yozuvlari (server xatolari,"
                        + " yuklash tezligi, ulanish holati). Texnik yozuvlardagi fayl yo'llari va uzun raqamlar"
                        + " yuborishdan oldin o'chiriladi.",
                "3. Nima yuborilmaydi? Chatlaringiz, yozishmalaringiz, xabar matnlari, chat nomlari, kontaktlaringiz,"
                        + " rasm, video va fayllaringizning o'zi. Shaxsiy ma'lumotdan yuqoridagi 5 ta profil axborotidan"
                        + " boshqa hech narsa yuborilmaydi.",
                "4. Boshqarish: Sozlamalar > Qo'shimcha > Diagnostika bo'limida istalgan vaqt o'chirib qo'yishingiz"
                        + " mumkin. Kirish ekranidagi katakchani belgilamasangiz, bu hisobotlar yuborilmaydi."
        };
        for (String text : paragraphs) {
            TextView paragraph = new TextView(activity);
            paragraph.setText(text);
            paragraph.setTextSize(15);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            params.bottomMargin = dp(activity, 12);
            layout.addView(paragraph, params);
        }

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(layout);
        new AlertDialog.Builder(activity)
                .setTitle("ParadoksGram: qanday ma'lumotlar yuboriladi")
                .setView(scroll)
                .setPositiveButton("Yopish", null)
                .show();
    }

    private static int dp(Activity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
