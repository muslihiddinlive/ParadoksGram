package uz.paradoks.gram;

import android.content.Context;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Toast;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.CheckBoxCell;
import org.telegram.ui.Components.LayoutHelper;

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

        Item(int id, long groupedId) {
            this.id = id;
            this.groupedId = groupedId;
        }
    }

    interface Picked {
        void onPicked(ArrayList<Item> items, String titleSuffix);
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
        builder.setPositiveButton("Klonlash", (d, w) -> {
            ArrayList<Item> result = new ArrayList<>();
            for (Item item : items) {
                for (String tag : item.tags) {
                    if (selected.contains(tag)) {
                        result.add(item);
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
            if (result.size() < items.size()) {
                for (String key : keys) {
                    if (selected.contains(key)) {
                        suffix.append('/').append(key.startsWith(".") ? key.substring(1) : key);
                    }
                }
            }
            picked.onPicked(result, suffix.toString());
        });
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        fragment.showDialog(builder.create());
    }

    private ParadoksCloneFilter() {
    }
}
