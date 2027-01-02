package uz.paradoks.gram;

import android.content.Context;
import android.util.TypedValue;
import android.widget.TextView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;

import org.telegram.messenger.ChatObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.CheckBoxCell;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.SlideChooseView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;

/** Selective clone: what kind of content each message holds, and the multi-select window. */
final class ParadoksCloneFilter {

    static final class Item {
        final int id;
        final long groupedId;
        /** A message is cloned when any of its tags is selected. */
        final ArrayList<String> tags = new ArrayList<>(2);

        int date;
        long size;
        /** Telegram file id, 0 for text: equal ids are the same file. */
        long mediaId;

        Item(int id, long groupedId) {
            this.id = id;
            this.groupedId = groupedId;
        }
    }

    interface Picked {
        /** target: id of an existing group, 0 to create a new one. */
        void onPicked(ArrayList<Item> items, String titleSuffix, long target);
    }

    private static final LinkedHashMap<String, String> LABELS = new LinkedHashMap<>();

    static {
        LABELS.put("matn", "Matnli xabarlar");
        LABELS.put("rasm", "Rasmlar");
        LABELS.put("video", "Videolar");
        LABELS.put("dumaloq", "Dumaloq videolar");
        LABELS.put("ovozli", "Ovozli xabarlar");
        LABELS.put("audio", "Audio / musiqa");
        LABELS.put("gif", "GIF");
        LABELS.put("stiker", "Stikerlar");
        LABELS.put("fayl", "Hujjatlar (barcha fayllar)");
        LABELS.put("boshqa", "Boshqa (so'rovnoma, joylashuv, kontakt)");
    }

    static Item itemOf(TLRPC.Message m) {
        Item item = new Item(m.id, m.grouped_id);
        TLRPC.MessageMedia media = m.media;
        item.date = m.date;
        if (media != null && media.document != null) {
            item.size = media.document.size;
            item.mediaId = media.document.id;
        } else if (media != null && media.photo != null) {
            item.mediaId = media.photo.id;
        }
        if (media == null || media instanceof TLRPC.TL_messageMediaEmpty || media instanceof TLRPC.TL_messageMediaWebPage) {
            item.tags.add("matn");
        } else if (media instanceof TLRPC.TL_messageMediaPhoto) {
            item.tags.add("rasm");
        } else if (media instanceof TLRPC.TL_messageMediaDocument && media.document != null) {
            tagDocument(item, media.document);
        } else {
            item.tags.add("boshqa");
        }
        return item;
    }

    private static void tagDocument(Item item, TLRPC.Document document) {
        String fileName = null;
        String kind = null;
        boolean sticker = false;
        boolean animated = false;
        for (TLRPC.DocumentAttribute a : document.attributes) {
            if (a instanceof TLRPC.TL_documentAttributeFilename) {
                fileName = a.file_name;
            } else if (a instanceof TLRPC.TL_documentAttributeSticker || a instanceof TLRPC.TL_documentAttributeCustomEmoji) {
                sticker = true;
            } else if (a instanceof TLRPC.TL_documentAttributeAnimated) {
                animated = true;
            } else if (a instanceof TLRPC.TL_documentAttributeVideo) {
                kind = a.round_message ? "dumaloq" : "video";
            } else if (a instanceof TLRPC.TL_documentAttributeAudio) {
                kind = a.voice ? "ovozli" : "audio";
            }
        }
        if (sticker) {
            item.tags.add("stiker");
            return;
        }
        if (animated) {
            item.tags.add("gif");
            return;
        }
        if ("ovozli".equals(kind) || "dumaloq".equals(kind)) {
            item.tags.add(kind);
            return;
        }
        item.tags.add(kind != null ? kind : "fayl");
        if (fileName != null) {
            int dot = fileName.lastIndexOf('.');
            if (dot >= 0) {
                String ext = fileName.substring(dot + 1).toLowerCase(Locale.US);
                if (ext.matches("[a-z0-9]{1,8}")) {
                    item.tags.add("." + ext);
                }
            }
        }
    }

    static void showPicker(BaseFragment fragment, ArrayList<Item> items, Picked picked) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        final HashMap<String, Integer> counts = new HashMap<>();
        for (Item item : items) {
            for (String tag : item.tags) {
                Integer c = counts.get(tag);
                counts.put(tag, c == null ? 1 : c + 1);
            }
        }
        final ArrayList<String> keys = new ArrayList<>();
        for (String key : LABELS.keySet()) {
            if (counts.containsKey(key)) {
                keys.add(key);
            }
        }
        ArrayList<String> extensions = new ArrayList<>();
        for (String key : counts.keySet()) {
            if (key.startsWith(".")) {
                extensions.add(key);
            }
        }
        Collections.sort(extensions, (a, b) -> counts.get(b) - counts.get(a));
        keys.addAll(extensions);

        final HashSet<String> selected = new HashSet<>();
        LinearLayout list = new LinearLayout(context);
        list.setOrientation(LinearLayout.VERTICAL);
        // Filters go first, so they are visible without scrolling past every file type.
        final int[] days = {0, 7, 30, 365};
        final long[] sizes = {0, 10, 100, 500};
        final int[] choice = new int[2];
        final boolean[] unique = {false};
        addSlider(fragment, list, "Sana", choice, 0, "Hammasi", "7 kun", "30 kun", "1 yil");
        addSlider(fragment, list, "Fayl hajmi", choice, 1, "Cheksiz", "10 MB", "100 MB", "500 MB");
        CheckBoxCell dup = new CheckBoxCell(context, 1, fragment.getResourceProvider());
        dup.setText("Dublikat fayllarsiz", "", false, false);
        dup.setOnClickListener(v -> {
            unique[0] = !unique[0];
            dup.setChecked(unique[0], true);
        });
        list.addView(dup, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
        for (String key : keys) {
            CheckBoxCell cell = new CheckBoxCell(context, 1, fragment.getResourceProvider());
            String label = key.startsWith(".") ? key + " fayllar" : LABELS.get(key);
            cell.setText(label, String.valueOf(counts.get(key)), false, false);
            cell.setBackground(Theme.getSelectorDrawable(false));
            cell.setOnClickListener(v -> {
                boolean on = !selected.contains(key);
                if (on) {
                    selected.add(key);
                } else {
                    selected.remove(key);
                }
                cell.setChecked(on, true);
            });
            list.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
        }
        ScrollView scroll = new ScrollView(context);
        scroll.addView(list);

        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle("Nimalarni klonlash kerak?");
        builder.setView(scroll);
        final Utilities.Callback<Long> finish = target -> {
            ArrayList<Item> result = new ArrayList<>();
            HashSet<Long> seen = new HashSet<>();
            long since = days[choice[0]] == 0 ? 0 : System.currentTimeMillis() / 1000 - days[choice[0]] * 86400L;
            long maxSize = sizes[choice[1]] * 1024 * 1024;
            for (Item item : items) {
                if (item.date < since || maxSize > 0 && item.size > maxSize) {
                    continue;
                }
                for (String tag : item.tags) {
                    // No type ticked means every type.
                    if (selected.isEmpty() || selected.contains(tag)) {
                        if (!unique[0] || item.mediaId == 0 || seen.add(item.mediaId)) {
                            result.add(item);
                        }
                        break;
                    }
                }
            }
            if (result.isEmpty()) {
                Toast.makeText(context, "Hech narsa tanlanmadi", Toast.LENGTH_LONG).show();
                return;
            }
            StringBuilder suffix = new StringBuilder("_clon");
            // Everything selected is a full clone: the plain name stays.
            if (!selected.isEmpty() && selected.size() < keys.size()) {
                for (String key : keys) {
                    if (selected.contains(key)) {
                        suffix.append('/').append(key.startsWith(".") ? key.substring(1) : key);
                    }
                }
            }
            picked.onPicked(result, suffix.toString(), target);
        };
        builder.setPositiveButton("Yangi guruhga", (d, w) -> finish.run(0L));
        builder.setNeutralButton("Mavjud guruhga", (d, w) -> chooseGroup(fragment, finish));
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        fragment.showDialog(builder.create());
    }

    /** A titled stepped slider; the chosen step is written to choice[index]. */
    private static void addSlider(BaseFragment fragment, LinearLayout list, String title, int[] choice, int index, String... names) {
        Context context = fragment.getParentActivity();
        TextView label = new TextView(context);
        label.setText(title);
        label.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        label.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, fragment.getResourceProvider()));
        list.addView(label, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 22, 8, 22, 0));
        SlideChooseView slider = new SlideChooseView(context, fragment.getResourceProvider());
        slider.setOptions(0, names);
        slider.setCallback(selected -> choice[index] = selected);
        list.addView(slider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    /** Groups from the chat list that the user created or administers. */
    private static void chooseGroup(BaseFragment fragment, Utilities.Callback<Long> finish) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        MessagesController mc = MessagesController.getInstance(fragment.getCurrentAccount());
        ArrayList<CharSequence> names = new ArrayList<>();
        ArrayList<Long> ids = new ArrayList<>();
        for (TLRPC.Dialog dialog : mc.getAllDialogs()) {
            TLRPC.Chat chat = dialog.id < 0 ? mc.getChat(-dialog.id) : null;
            if (chat != null && ChatObject.isMegagroup(chat) && (chat.creator || chat.admin_rights != null)) {
                names.add(chat.title);
                ids.add(chat.id);
            }
        }
        if (ids.isEmpty()) {
            Toast.makeText(context, "Mos guruh topilmadi", Toast.LENGTH_LONG).show();
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle("Qaysi guruhga?");
        builder.setItems(names.toArray(new CharSequence[0]), (d, which) -> finish.run(ids.get(which)));
        fragment.showDialog(builder.create());
    }

    private ParadoksCloneFilter() {
    }
}
