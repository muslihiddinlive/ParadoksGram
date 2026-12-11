package uz.paradoks.gram;

import android.widget.Toast;

import org.telegram.messenger.DialogObject;
import org.telegram.messenger.MediaDataController;
import org.telegram.ui.ActionBar.BaseFragment;

import java.util.ArrayList;

/** Actions of the chat list selection menu that Telegram does not have (home screen shortcuts). */
public final class ParadoksDialogActions {

    private static final int MAX_SHORTCUTS = 5;

    private ParadoksDialogActions() {
    }

    private static void toast(BaseFragment fragment, String text) {
        if (fragment.getParentActivity() != null) {
            Toast.makeText(fragment.getParentActivity(), text, Toast.LENGTH_SHORT).show();
        }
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
