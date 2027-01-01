package org.telegram.ui;

import android.content.Context;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaBackupController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.util.ArrayList;

/**
 * Sozlamalar: "Media bazasi" (fon rejimi). Ulanishdan oldin foydalanuvchi
 * server nima qilishini to'liq o'qib, aniq rozilik beradi; ulangandan keyin
 * serverdagi HAQIQIY holat ko'rsatiladi.
 */
public class MediaBackupSettingsActivity extends BaseFragment {

    private RecyclerListView listView;
    private ListAdapter adapter;

    private static final int ROW_HEADER = 0;
    private static final int ROW_CONNECT_TOGGLE = 1;
    private static final int ROW_STATUS = 2;
    private static final int ROW_INFO = 3;

    private final ArrayList<Integer> rows = new ArrayList<>();

    private String statusState;   // null - hali bilinmaydi
    private String statusError;
    private String statusFailure; // so'rov o'zi muvaffaqiyatsiz bo'lsa
    private AlertDialog progressDialog;

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(LocaleController.getString("MediaBackupSettings", R.string.MediaBackupSettings));
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });

        fragmentView = new FrameLayout(context);
        FrameLayout frameLayout = (FrameLayout) fragmentView;
        frameLayout.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setAdapter(adapter = new ListAdapter());
        frameLayout.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        listView.setOnItemClickListener((view, position) -> {
            if (rows.get(position) == ROW_CONNECT_TOGGLE) {
                onConnectToggleClicked();
            }
        });

        updateRows();
        return fragmentView;
    }

    @Override
    public void onResume() {
        super.onResume();
        refreshStatus();
    }

    @Override
    public void onFragmentDestroy() {
        dismissProgress();
        super.onFragmentDestroy();
    }

    private boolean backupEnabled() {
        return MediaBackupController.getInstance().isEnabled(currentAccount);
    }

    private void refreshStatus() {
        if (!backupEnabled()) {
            statusState = null;
            statusError = null;
            statusFailure = null;
            updateRows();
            return;
        }
        MediaBackupController.getInstance().refreshStatus(currentAccount, new MediaBackupController.StatusCallback() {
            @Override
            public void onStatus(String state, String error) {
                statusState = state;
                statusError = error;
                statusFailure = null;
                updateRows();
            }

            @Override
            public void onError(String message) {
                statusFailure = message;
                updateRows();
            }
        });
    }

    private void updateRows() {
        rows.clear();
        rows.add(ROW_HEADER);
        rows.add(ROW_CONNECT_TOGGLE);
        if (backupEnabled()) {
            rows.add(ROW_STATUS);
        }
        rows.add(ROW_INFO);
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private String statusText() {
        long target = MediaBackupController.getInstance().getTargetChatId(currentAccount);
        String name = target != 0
                ? uz.paradoks.gram.ParadoksDeletedDbActivity.nameOf(getMessagesController(), target)
                : "?";
        if (statusFailure != null) {
            return LocaleController.formatString("MediaBackupStatusUnknown", R.string.MediaBackupStatusUnknown, statusFailure);
        }
        if (statusState == null) {
            return LocaleController.getString("MediaBackupStatusChecking", R.string.MediaBackupStatusChecking);
        }
        switch (statusState) {
            case "connected":
                return LocaleController.formatString("MediaBackupStatusConnected", R.string.MediaBackupStatusConnected, name);
            case "reconnecting":
                return LocaleController.getString("MediaBackupStatusReconnecting", R.string.MediaBackupStatusReconnecting);
            case "target_unavailable":
                return LocaleController.formatString("MediaBackupStatusTarget", R.string.MediaBackupStatusTarget, name);
            case "revoked":
                return LocaleController.getString("MediaBackupStatusRevoked", R.string.MediaBackupStatusRevoked);
            default:
                return LocaleController.formatString("MediaBackupStatusUnknown", R.string.MediaBackupStatusUnknown,
                        statusError != null ? statusError : statusState);
        }
    }

    // ---- ulash / uzish ----

    private void onConnectToggleClicked() {
        if (backupEnabled()) {
            disconnect();
            return;
        }
        // Nusxa saqlanadigan chat "O'chirilgan media bazasi"da tanlangan bo'lishi kerak.
        long target = uz.paradoks.gram.ParadoksConfig.dbTarget(currentAccount);
        if (target == 0) {
            showError(LocaleController.getString("MediaBackupNoTarget", R.string.MediaBackupNoTarget));
            return;
        }
        confirmConnect(target);
    }

    private void disconnect() {
        showProgress();
        MediaBackupController.getInstance().disable(currentAccount, new MediaBackupController.Callback() {
            @Override
            public void onSuccess() {
                dismissProgress();
                statusState = null;
                updateRows();
            }

            @Override
            public void onError(String message) {
                dismissProgress();
                offerForgetLocally(message);
            }
        });
    }

    /** Server javob bermasa, foydalanuvchi qurilmadagi yozuvni o'zi olib tashlashi mumkin. */
    private void offerForgetLocally(String message) {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle(LocaleController.getString("MediaBackupSettings", R.string.MediaBackupSettings));
        builder.setMessage(message + "\n\n" + LocaleController.getString("MediaBackupDisconnectForce", R.string.MediaBackupDisconnectForce));
        builder.setPositiveButton(LocaleController.getString("MediaBackupForgetLocally", R.string.MediaBackupForgetLocally), (dialog, which) -> {
            MediaBackupController.getInstance().forgetLocally(currentAccount);
            statusState = null;
            updateRows();
        });
        builder.setNegativeButton(LocaleController.getString("Cancel", R.string.Cancel), null);
        showDialog(builder.create());
    }

    private void confirmConnect(long targetDialogId) {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        String name = uz.paradoks.gram.ParadoksDeletedDbActivity.nameOf(getMessagesController(), targetDialogId);
        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle(LocaleController.getString("MediaBackupConnectTitle", R.string.MediaBackupConnectTitle));
        builder.setMessage(LocaleController.formatString("MediaBackupConnectConsent", R.string.MediaBackupConnectConsent,
                MediaBackupController.getServerHost(), name));
        builder.setPositiveButton(LocaleController.getString("MediaBackupConnectAccept", R.string.MediaBackupConnectAccept), (dialog, which) -> connect(targetDialogId));
        builder.setNegativeButton(LocaleController.getString("Cancel", R.string.Cancel), null);
        showDialog(builder.create());
    }

    private void connect(long targetDialogId) {
        showProgress();
        MediaBackupController.getInstance().connectViaQr(currentAccount, targetDialogId, new MediaBackupController.Callback() {
            @Override
            public void onSuccess() {
                dismissProgress();
                Context context = getParentActivity();
                if (context != null) {
                    Toast.makeText(context, LocaleController.getString("MediaBackupEnabled", R.string.MediaBackupEnabled), Toast.LENGTH_SHORT).show();
                }
                refreshStatus();
            }

            @Override
            public void onError(String message) {
                dismissProgress();
                showError(message);
            }

            @Override
            public void onPasswordRequired() {
                dismissProgress();
                askPassword(this, null);
            }

            @Override
            public void onPasswordRejected(String message) {
                dismissProgress();
                askPassword(this, message);
            }
        });
    }

    /** Akkauntda 2FA yoqilgan bo'lsa - parol bir martalik serverga yuboriladi, saqlanmaydi. */
    private void askPassword(MediaBackupController.Callback callback, String error) {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        final EditText editText = new EditText(context);
        editText.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        editText.setTransformationMethod(PasswordTransformationMethod.getInstance());
        editText.setHint("Ikki bosqichli parol");
        int pad = AndroidUtilities.dp(16);
        editText.setPadding(pad, pad, pad, pad);

        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle("Parol kerak");
        builder.setMessage((error != null ? error + "\n\n" : "")
                + "Akkountingizda ikki bosqichli tasdiqlash (2FA) yoqilgan. Parol bir martalik serverga yuboriladi va saqlanmaydi.");
        builder.setView(editText);
        builder.setPositiveButton(LocaleController.getString("Continue", R.string.Continue), (dialog, which) -> {
            String password = editText.getText().toString();
            if (password.isEmpty()) {
                showError("Parol bo'sh bo'lishi mumkin emas");
                return;
            }
            showProgress();
            MediaBackupController.getInstance().submitQrPassword(password, callback);
        });
        builder.setNegativeButton(LocaleController.getString("Cancel", R.string.Cancel), null);
        showDialog(builder.create());
    }

    private void showProgress() {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        dismissProgress();
        progressDialog = new AlertDialog(context, AlertDialog.ALERT_TYPE_SPINNER);
        progressDialog.setCanCancel(false);
        progressDialog.show();
    }

    private void dismissProgress() {
        if (progressDialog != null) {
            try {
                progressDialog.dismiss();
            } catch (Exception ignore) {
            }
            progressDialog = null;
        }
    }

    private void showError(String message) {
        Context context = getParentActivity();
        if (context != null) {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show();
        }
    }

    private class ListAdapter extends RecyclerListView.SelectionAdapter {
        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view;
            if (viewType == ROW_HEADER) {
                view = new HeaderCell(getContext());
            } else if (viewType == ROW_INFO || viewType == ROW_STATUS) {
                view = new TextInfoPrivacyCell(getContext());
            } else {
                view = new TextCheckCell(getContext());
            }
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            int row = rows.get(position);
            if (row == ROW_HEADER) {
                ((HeaderCell) holder.itemView).setText(LocaleController.getString("MediaBackupHeader", R.string.MediaBackupHeader));
            } else if (row == ROW_CONNECT_TOGGLE) {
                ((TextCheckCell) holder.itemView).setTextAndCheck(
                        LocaleController.getString("MediaBackupConnectRow", R.string.MediaBackupConnectRow),
                        backupEnabled(),
                        false
                );
            } else if (row == ROW_STATUS) {
                ((TextInfoPrivacyCell) holder.itemView).setText(statusText());
            } else if (row == ROW_INFO) {
                ((TextInfoPrivacyCell) holder.itemView).setText(LocaleController.getString("MediaBackupInfo", R.string.MediaBackupInfo));
            }
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return holder.getItemViewType() == ROW_CONNECT_TOGGLE;
        }

        @Override
        public int getItemCount() {
            return rows.size();
        }

        @Override
        public int getItemViewType(int position) {
            return rows.get(position);
        }
    }
}
