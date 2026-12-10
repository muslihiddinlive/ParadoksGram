package uz.paradoks.gram;

import android.content.Context;
import android.text.InputType;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessagesController;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.FiltersListBottomSheet;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.FilterCreateActivity;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;

/**
 * Actions of the chat list selection menu that Telegram does not have: favorites, categories and home screen shortcuts.
 * Favorites and categories are real Telegram folders, so they show up as tabs and sync with the account.
 */
public final class ParadoksDialogActions {

    /** The folder behind "Saralanganlarga kiritish". */
    public static final String FAVORITES_NAME = "Saralanganlar";

    private static final int MAX_SHORTCUTS = 5;

    private ParadoksDialogActions() {
    }

    // ------------------------------------------------------------------ folders

    private static MessagesController.DialogFilter findFolder(BaseFragment fragment, String name) {
        for (MessagesController.DialogFilter filter : fragment.getMessagesController().dialogFilters) {
            if (!filter.isDefault() && filter.name != null && filter.name.trim().equalsIgnoreCase(name)) {
                return filter;
            }
        }
        return null;
    }

    private static boolean canCreateFolder(BaseFragment fragment) {
        MessagesController controller = fragment.getMessagesController();
        int limit = fragment.getUserConfig().isPremium() ? controller.dialogFiltersLimitPremium : controller.dialogFiltersLimitDefault;
        return controller.dialogFilters.size() - 1 < limit;
    }

    private static void toast(BaseFragment fragment, String text) {
        if (fragment.getParentActivity() != null) {
            Toast.makeText(fragment.getParentActivity(), text, Toast.LENGTH_SHORT).show();
        }
    }

    /** Adds the chats to an existing folder (same rules and limits as the standard "Jildga qo'shish"). */
    private static void addToFolder(BaseFragment fragment, MessagesController.DialogFilter filter, ArrayList<Long> ids, Runnable done) {
        ArrayList<Long> toAdd = FiltersListBottomSheet.getDialogsCount(fragment, filter, ids, true, false);
        if (toAdd.isEmpty()) {
            toast(fragment, "Tanlangan chatlar allaqachon \"" + filter.name + "\" jildida");
            return;
        }
        MessagesController controller = fragment.getMessagesController();
        int total = filter.alwaysShow.size() + toAdd.size();
        boolean premium = fragment.getUserConfig().isPremium();
        if ((total > controller.dialogFiltersChatsLimitDefault && !premium) || total > controller.dialogFiltersChatsLimitPremium) {
            toast(fragment, "\"" + filter.name + "\" jildiga bundan ko'p chat sig'maydi");
            return;
        }
        for (Long did : toAdd) {
            filter.neverShow.remove(did);
        }
        filter.alwaysShow.addAll(toAdd);
        FilterCreateActivity.saveFilterToServer(filter, filter.flags, filter.name, filter.entities, filter.title_noanimate, filter.color,
                filter.alwaysShow, filter.neverShow, filter.pinnedDialogs, false, false, true, true, false, fragment, null);
        toast(fragment, toAdd.size() + " ta chat \"" + filter.name + "\" jildiga qo'shildi");
        if (done != null) {
            done.run();
        }
    }

    /** Creates a new folder that contains just these chats. */
    private static void createFolderWith(BaseFragment fragment, String name, ArrayList<Long> ids, Runnable done) {
        if (!canCreateFolder(fragment)) {
            toast(fragment, "Jildlar limiti to'lgan. Avval keraksiz jildni o'chiring");
            return;
        }
        MessagesController.DialogFilter filter = new MessagesController.DialogFilter();
        filter.id = 2;
        while (fragment.getMessagesController().dialogFiltersById.get(filter.id) != null) {
            filter.id++;
        }
        filter.name = name;
        filter.color = (int) (Math.random() * 8);
        ArrayList<Long> always = new ArrayList<>();
        for (Long did : ids) {
            if (!DialogObject.isEncryptedDialog(did)) {
                always.add(did);
            }
        }
        FilterCreateActivity.saveFilterToServer(filter, 0, name, new ArrayList<TLRPC.MessageEntity>(), false, filter.color,
                always, new ArrayList<Long>(), filter.pinnedDialogs, true, false, true, true, false, fragment, null);
        toast(fragment, "\"" + name + "\" jildi yaratildi, " + always.size() + " ta chat qo'shildi");
        if (done != null) {
            done.run();
        }
    }

    // ------------------------------------------------------------------ favorites

    /** True when every given chat is already in the favorites folder. */
    public static boolean allFavorite(BaseFragment fragment, ArrayList<Long> ids) {
        MessagesController.DialogFilter filter = findFolder(fragment, FAVORITES_NAME);
        if (filter == null || ids == null || ids.isEmpty()) {
            return false;
        }
        for (Long did : ids) {
            if (!filter.alwaysShow.contains(did)) {
                return false;
            }
        }
        return true;
    }

    /** Adds the chats to the favorites folder (created on first use) or, when they are all in it already, removes them. */
    public static void toggleFavorites(BaseFragment fragment, ArrayList<Long> dialogIds, Runnable done) {
        if (fragment == null || dialogIds == null || dialogIds.isEmpty()) {
            return;
        }
        final ArrayList<Long> ids = new ArrayList<>(dialogIds);
        MessagesController.DialogFilter filter = findFolder(fragment, FAVORITES_NAME);
        if (filter == null) {
            createFolderWith(fragment, FAVORITES_NAME, ids, done);
            return;
        }
        if (allFavorite(fragment, ids)) {
            for (Long did : ids) {
                filter.alwaysShow.remove(did);
                filter.pinnedDialogs.delete(did);
            }
            FilterCreateActivity.saveFilterToServer(filter, filter.flags, filter.name, filter.entities, filter.title_noanimate, filter.color,
                    filter.alwaysShow, filter.neverShow, filter.pinnedDialogs, false, false, true, false, false, fragment, null);
            toast(fragment, ids.size() + " ta chat saralanganlardan olib tashlandi");
            if (done != null) {
                done.run();
            }
        } else {
            addToFolder(fragment, filter, ids, done);
        }
    }

    // ------------------------------------------------------------------ category

    /** "Toifaga qo'shish": pick one of your folders or create a new category on the spot. */
    public static void showCategorySheet(BaseFragment fragment, ArrayList<Long> dialogIds, Runnable done) {
        if (fragment == null || fragment.getParentActivity() == null || dialogIds == null || dialogIds.isEmpty()) {
            return;
        }
        final ArrayList<Long> ids = new ArrayList<>(dialogIds);
        final ArrayList<MessagesController.DialogFilter> folders = new ArrayList<>();
        for (MessagesController.DialogFilter filter : fragment.getMessagesController().dialogFilters) {
            if (!filter.isDefault()) {
                folders.add(filter);
            }
        }
        final String[] items = new String[folders.size() + 1];
        for (int i = 0; i < folders.size(); i++) {
            items[i] = folders.get(i).name;
        }
        items[folders.size()] = "+ Yangi toifa";
        AlertDialog.Builder builder = new AlertDialog.Builder(fragment.getParentActivity());
        builder.setTitle("Toifaga qo'shish");
        builder.setItems(items, (dialog, which) -> {
            if (which < folders.size()) {
                addToFolder(fragment, folders.get(which), ids, done);
            } else {
                askNewCategoryName(fragment, ids, done);
            }
        });
        builder.setNegativeButton("Bekor qilish", null);
        fragment.showDialog(builder.create());
    }

    private static void askNewCategoryName(BaseFragment fragment, ArrayList<Long> ids, Runnable done) {
        Context context = fragment.getParentActivity();
        if (context == null) {
            return;
        }
        EditText input = new EditText(context);
        input.setHint("Toifa nomi");
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        input.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        FrameLayout wrap = new FrameLayout(context);
        wrap.setPadding(AndroidUtilities.dp(22), AndroidUtilities.dp(6), AndroidUtilities.dp(22), 0);
        wrap.addView(input, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle("Yangi toifa");
        builder.setView(wrap);
        builder.setPositiveButton("Yaratish", (d, w) -> {
            String name = input.getText().toString().trim();
            if (name.isEmpty()) {
                toast(fragment, "Toifa nomini yozing");
                return;
            }
            MessagesController.DialogFilter existing = findFolder(fragment, name);
            if (existing != null) {
                addToFolder(fragment, existing, ids, done);
            } else {
                createFolderWith(fragment, name.length() > 12 ? name.substring(0, 12) : name, ids, done);
            }
        });
        builder.setNegativeButton("Bekor qilish", null);
        fragment.showDialog(builder.create());
        AndroidUtilities.runOnUIThread(() -> {
            input.requestFocus();
            AndroidUtilities.showKeyboard(input);
        }, 200);
    }

    // ------------------------------------------------------------------ shortcut

    /** "Bosh ekranga chiqarish": pins a home screen shortcut for each chat (Android asks to confirm each one). */
    public static void addShortcuts(BaseFragment fragment, int account, ArrayList<Long> dialogIds) {
        if (fragment == null || dialogIds == null || dialogIds.isEmpty()) {
            return;
        }
        int added = 0;
        for (Long did : dialogIds) {
            if (DialogObject.isEncryptedDialog(did) || DialogObject.isFolderDialogId(did)) {
                continue;
            }
            if (added >= MAX_SHORTCUTS) {
                toast(fragment, "Bir vaqtda eng ko'pi bilan " + MAX_SHORTCUTS + " ta chat bosh ekranga chiqariladi");
                break;
            }
            MediaDataController.getInstance(account).installShortcut(did, MediaDataController.SHORTCUT_TYPE_USER_OR_CHAT);
            added++;
        }
        if (added == 0) {
            toast(fragment, "Maxfiy chatni bosh ekranga chiqarib bo'lmaydi");
        }
    }
}
