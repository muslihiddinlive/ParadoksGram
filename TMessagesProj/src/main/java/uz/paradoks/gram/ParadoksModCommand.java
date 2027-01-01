package uz.paradoks.gram;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Moderatsiya buyrug'ini tahlil qilish. Android'ga bog'liq emas, alohida tekshirsa bo'ladi. */
public final class ParadoksModCommand {

    private static final Set<String> NAMES = new HashSet<>(Arrays.asList(
            "ban", "unban", "kick", "mute", "unmute", "ad", "unad", "warn", "unwarn",
            "del", "purge", "pin", "unpin", "ro", "unro", "log", "info"));

    /** Telegram 30 soniyadan qisqa va 366 kundan uzun muddatni "umrbod" deb oladi. */
    private static final int MIN_SECONDS = 60;
    private static final int MAX_SECONDS = 366 * 86400;

    public final String name;
    /** "@username" yoki raqamli id; yozilmagan bo'lsa null. */
    public final String target;
    /** Soniyada; 0 = muddatsiz. */
    public final int seconds;
    /** Qolgan matn (sabab yoki admin unvoni). */
    public final String rest;

    private ParadoksModCommand(String name, String target, int seconds, String rest) {
        this.name = name;
        this.target = target;
        this.seconds = seconds;
        this.rest = rest;
    }

    /** Buyruq bo'lmasa null: bunday matn oddiy xabar sifatida yuboriladi. */
    public static ParadoksModCommand parse(CharSequence text) {
        if (text == null) {
            return null;
        }
        String s = text.toString().trim();
        if (s.length() < 2 || s.charAt(0) != '.' || s.indexOf('\n') >= 0) {
            return null;
        }
        String[] parts = s.substring(1).split("\\s+");
        String name = parts[0].toLowerCase(Locale.US);
        if (!NAMES.contains(name)) {
            return null;
        }
        String target = null;
        int seconds = 0;
        StringBuilder rest = new StringBuilder();
        for (int i = 1; i < parts.length; i++) {
            String p = parts[i];
            if (target == null && rest.length() == 0 && (p.matches("@[A-Za-z0-9_]{4,32}") || p.matches("\\d{5,15}"))) {
                target = p;
            } else if (seconds == 0 && rest.length() == 0 && (name.equals("mute") || name.equals("ban") || name.equals("ro")) && duration(p) > 0) {
                seconds = duration(p);
            } else {
                if (rest.length() > 0) {
                    rest.append(' ');
                }
                rest.append(p);
            }
        }
        return new ParadoksModCommand(name, target, seconds, rest.toString());
    }

    /** "10m", "2h", "3d", "1w" -> soniya; boshqa narsa -> 0. */
    static int duration(String p) {
        if (!p.matches("\\d{1,6}[mhdwMHDW]")) {
            return 0;
        }
        long n = Long.parseLong(p.substring(0, p.length() - 1));
        if (n == 0) {
            return 0;
        }
        char unit = Character.toLowerCase(p.charAt(p.length() - 1));
        long mul = unit == 'm' ? 60 : unit == 'h' ? 3600 : unit == 'd' ? 86400 : 7 * 86400;
        return (int) Math.max(MIN_SECONDS, Math.min(MAX_SECONDS, n * mul));
    }

    public static String humanDuration(int seconds) {
        if (seconds <= 0) {
            return "muddatsiz";
        }
        if (seconds % 86400 == 0) {
            return (seconds / 86400) + " kun";
        }
        if (seconds % 3600 == 0) {
            return (seconds / 3600) + " soat";
        }
        return (seconds / 60) + " daqiqa";
    }
}
