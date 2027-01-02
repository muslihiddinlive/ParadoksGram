package uz.paradoks.gram;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.CheckBoxCell;
import org.telegram.ui.ChatActivity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;

/** Counters tools: chart, search, sort, dead chats, deleted accounts, weekly activity, bulk actions. */
public class ParadoksCountersTools extends BaseFragment {

    private static final String[] FILTERS = {"Hammasi", "1 oydan beri jim", "3 oydan beri jim", "6 oydan beri jim", "O'chirilgan hisoblar", "Eng faol (7 kun)"};
    private static final String[] SORTS = {"oxirgi faollik", "nomi", "o'qilmagan"};
    private static final int DELETED = 4, ACTIVE = 5, LIMIT = 50;

    private static class Entry {
        long id;
        TLRPC.Dialog dialog; // null for a contact without a chat
        String name;
    }

    private final ArrayList<Entry> shown = new ArrayList<>();
    private final HashSet<Long> selected = new HashSet<>();
    private final HashMap<Long, Integer> weekly = new HashMap<>();
    private int filter, sort;
    private boolean activityAsked;
    private String query = "";
    private BaseAdapter adapter;
    private TextView filterView, sortView;

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setTitle("Boshqarish va tozalash");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));

        LinearLayout head = new LinearLayout(context);
        head.setOrientation(LinearLayout.VERTICAL);
        head.addView(new Ring(context), new LinearLayout.LayoutParams(-1, dp(130)));
        EditText search = new EditText(context);
        search.setHint("Qidirish");
        search.setSingleLine(true);
        search.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        search.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            public void onTextChanged(CharSequence s, int a, int b, int c) {
                query = s.toString().toLowerCase(Locale.getDefault());
                rebuild();
            }

            public void afterTextChanged(Editable s) {
            }
        });
        head.addView(search, new LinearLayout.LayoutParams(-1, -2));
        filterView = button(context, head, v -> {
            filter = (filter + 1) % FILTERS.length;
            selected.clear();
            if (filter == ACTIVE) {
                loadActivity();
            }
            rebuild();
        });
        sortView = button(context, head, v -> {
            sort = (sort + 1) % SORTS.length;
            rebuild();
        });

        ListView list = new ListView(context);
        list.addHeaderView(head, null, false);
        adapter = new BaseAdapter() {
            public int getCount() {
                return shown.size();
            }

            public Object getItem(int i) {
                return shown.get(i);
            }

            public long getItemId(int i) {
                return shown.get(i).id;
            }

            public View getView(int i, View old, ViewGroup parent) {
                CheckBoxCell cell = old instanceof CheckBoxCell ? (CheckBoxCell) old : new CheckBoxCell(context, 1, getResourceProvider());
                Entry e = shown.get(i);
                String value = filter == ACTIVE ? "≈" + weekly.get(e.id) : e.dialog != null && e.dialog.unread_count > 0 ? String.valueOf(e.dialog.unread_count) : "";
                cell.setText(e.name, value, selected.contains(e.id), true);
                cell.setOnClickListener(v -> {
                    if (!selected.remove(e.id)) {
                        selected.add(e.id);
                    }
                    notifyDataSetChanged();
                });
                cell.setOnLongClickListener(v -> {
                    presentFragment(ChatActivity.of(e.id));
                    return true;
                });
                return cell;
            }
        };
        list.setAdapter(adapter);
        root.addView(list, new LinearLayout.LayoutParams(-1, 0, 1f));

        LinearLayout bar = new LinearLayout(context);
        String[] actions = {"Hammasi", "O'qilgan", "Arxiv", "Ovozsiz", "O'chirish"};
        for (int i = 0; i < actions.length; i++) {
            final int action = i;
            TextView b = new TextView(context);
            b.setText(actions[i]);
            b.setGravity(Gravity.CENTER);
            b.setTextColor(Theme.getColor(i == 4 ? Theme.key_text_RedBold : Theme.key_windowBackgroundWhiteBlueText));
            b.setOnClickListener(v -> act(action));
            bar.addView(b, new LinearLayout.LayoutParams(0, dp(52), 1f));
        }
        root.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        rebuild();
        fragmentView = root;
        return root;
    }

    private TextView button(Context context, LinearLayout parent, View.OnClickListener click) {
        TextView b = new TextView(context);
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        b.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        GradientDrawable card = new GradientDrawable();
        card.setColor(0x14808890);
        card.setStroke(dp(1), 0x30808890);
        card.setCornerRadius(dp(16));
        b.setBackground(card);
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(dp(8), dp(3), dp(8), dp(3));
        parent.addView(b, lp);
        return b;
    }

    private String nameOf(long id) {
        MessagesController mc = getMessagesController();
        if (DialogObject.isUserDialog(id)) {
            TLRPC.User u = mc.getUser(id);
            if (u == null) {
                return null;
            }
            return UserObject.isDeleted(u) ? "O'chirilgan hisob (" + id + ")" : UserObject.getUserName(u);
        }
        TLRPC.Chat c = mc.getChat(-id);
        return c == null ? null : c.title;
    }

    private void rebuild() {
        MessagesController mc = getMessagesController();
        ArrayList<Entry> all = new ArrayList<>();
        HashSet<Long> seen = new HashSet<>();
        long self = UserConfig.getInstance(currentAccount).getClientUserId();
        long now = System.currentTimeMillis() / 1000;
        int months = filter == 1 ? 1 : filter == 2 ? 3 : filter == 3 ? 6 : 0;
        for (TLRPC.Dialog d : mc.getAllDialogs()) {
            if (d instanceof TLRPC.TL_dialogFolder || DialogObject.isEncryptedDialog(d.id) || d.id == self) {
                continue;
            }
            if (months > 0 && (d.last_message_date <= 0 || d.last_message_date > now - months * 30L * 86400)) {
                continue;
            }
            if (filter == ACTIVE && !weekly.containsKey(d.id)) {
                continue;
            }
            add(all, seen, d.id, d);
        }
        if (filter == DELETED) {
            for (TLRPC.TL_contact c : ContactsController.getInstance(currentAccount).contacts) {
                add(all, seen, c.user_id, null);
            }
        }
        shown.clear();
        for (Entry e : all) {
            if (filter == DELETED && !(DialogObject.isUserDialog(e.id) && UserObject.isDeleted(mc.getUser(e.id)))) {
                continue;
            }
            if (e.name.toLowerCase(Locale.getDefault()).contains(query)) {
                shown.add(e);
            }
        }
        shown.sort((a, b) -> {
            if (filter == ACTIVE) {
                return weekly.get(b.id) - weekly.get(a.id);
            }
            if (sort == 1) {
                return a.name.compareToIgnoreCase(b.name);
            }
            if (a.dialog == null || b.dialog == null) {
                return 0;
            }
            return sort == 2 ? b.dialog.unread_count - a.dialog.unread_count : b.dialog.last_message_date - a.dialog.last_message_date;
        });
        filterView.setText("Ko'rsatish: " + FILTERS[filter] + " (" + shown.size() + ")");
        sortView.setText("Saralash: " + SORTS[sort]);
        adapter.notifyDataSetChanged();
    }

    private void add(ArrayList<Entry> all, HashSet<Long> seen, long id, TLRPC.Dialog d) {
        String name = nameOf(id);
        if (name != null && seen.add(id)) {
            Entry e = new Entry();
            e.id = id;
            e.dialog = d;
            e.name = name;
            all.add(e);
        }
    }

    /** Message ids in channels and supergroups are sequential, so newest id minus the id a week ago is the volume. */
    private void loadActivity() {
        if (activityAsked) {
            return;
        }
        activityAsked = true;
        MessagesController mc = getMessagesController();
        int weekAgo = (int) (System.currentTimeMillis() / 1000) - 7 * 86400;
        int asked = 0;
        for (TLRPC.Dialog d : new ArrayList<>(mc.getAllDialogs())) {
            TLRPC.Chat c = d.id < 0 ? mc.getChat(-d.id) : null;
            if (c == null || !ChatObject.isChannel(c) || d.last_message_date < weekAgo || asked >= 25) {
                continue;
            }
            asked++;
            TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
            req.peer = mc.getInputPeer(d.id);
            req.offset_date = weekAgo;
            req.limit = 1;
            ConnectionsManager.getInstance(currentAccount).sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {
                if (res instanceof TLRPC.messages_Messages) {
                    TLRPC.messages_Messages m = (TLRPC.messages_Messages) res;
                    int before = m.messages.isEmpty() ? 0 : m.messages.get(0).id;
                    weekly.put(d.id, Math.max(0, d.top_message - before));
                    if (filter == ACTIVE) {
                        rebuild();
                    }
                }
            }));
        }
    }

    private void act(int action) {
        Context context = getParentActivity();
        if (context == null) {
            return;
        }
        if (action == 0) {
            boolean all = selected.size() >= Math.min(LIMIT, shown.size());
            selected.clear();
            if (!all) {
                for (int i = 0; i < shown.size() && i < LIMIT; i++) {
                    selected.add(shown.get(i).id);
                }
            }
            adapter.notifyDataSetChanged();
            return;
        }
        ArrayList<Entry> chosen = new ArrayList<>();
        for (Entry e : shown) {
            if (selected.contains(e.id) && chosen.size() < LIMIT) {
                chosen.add(e);
            }
        }
        if (chosen.isEmpty()) {
            Toast.makeText(context, "Avval chatlarni belgilang", Toast.LENGTH_SHORT).show();
            return;
        }
        if (action != 4) {
            apply(action, chosen);
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(context);
        builder.setTitle(chosen.size() + " ta chat o'chirilsinmi?");
        builder.setMessage("Shaxsiy chatlar o'chiriladi, guruh va kanallardan chiqiladi. O'zingiz yaratgan guruhlarga tegilmaydi. Qaytarib bo'lmaydi.");
        builder.setPositiveButton("O'chirish", (d, w) -> apply(action, chosen));
        builder.setNegativeButton("Bekor qilish", null);
        showDialog(builder.create());
    }

    private void apply(int action, ArrayList<Entry> chosen) {
        MessagesController mc = getMessagesController();
        ArrayList<TLRPC.User> deadContacts = new ArrayList<>();
        for (Entry e : chosen) {
            TLRPC.Dialog d = e.dialog;
            if (action == 1 && d != null) {
                if (mc.isForum(e.id)) {
                    mc.markAllTopicsAsRead(e.id);
                }
                mc.markMentionsAsRead(e.id, 0);
                mc.markDialogAsRead(e.id, d.top_message, d.top_message, d.last_message_date, false, 0, 0, true, 0);
            } else if (action == 2 && d != null) {
                mc.addDialogToFolder(e.id, 1, -1, 0);
            } else if (action == 3) {
                NotificationsController.getInstance(currentAccount).setDialogNotificationsSettings(e.id, 0, NotificationsController.SETTING_MUTE_FOREVER);
            } else if (action == 4) {
                if (DialogObject.isUserDialog(e.id)) {
                    TLRPC.User u = mc.getUser(e.id);
                    if (UserObject.isDeleted(u)) {
                        deadContacts.add(u);
                    }
                    if (d != null) {
                        mc.deleteDialog(e.id, 0, false);
                    }
                } else {
                    TLRPC.Chat c = mc.getChat(-e.id);
                    if (c == null || c.creator) {
                        continue;
                    }
                    if (ChatObject.isNotInChat(c)) {
                        mc.deleteDialog(e.id, 0, false);
                    } else {
                        mc.deleteParticipantFromChat(-e.id, mc.getUser(UserConfig.getInstance(currentAccount).getClientUserId()), null, false, false);
                    }
                }
            }
        }
        if (!deadContacts.isEmpty()) {
            ContactsController.getInstance(currentAccount).deleteContact(deadContacts, false);
        }
        selected.clear();
        AndroidUtilities.runOnUIThread(this::rebuild, 600);
    }

    /** Ring chart of people, bots, groups and channels. */
    private class Ring extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Ring(Context context) {
            super(context);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            MessagesController mc = getMessagesController();
            int[] n = new int[4];
            for (TLRPC.Dialog d : mc.getAllDialogs()) {
                if (DialogObject.isUserDialog(d.id)) {
                    TLRPC.User u = mc.getUser(d.id);
                    n[u != null && u.bot ? 1 : 0]++;
                } else if (DialogObject.isChatDialog(d.id)) {
                    TLRPC.Chat c = mc.getChat(-d.id);
                    if (c != null) {
                        n[ChatObject.isChannelAndNotMegaGroup(c) ? 3 : 2]++;
                    }
                }
            }
            int total = Math.max(1, n[0] + n[1] + n[2] + n[3]);
            int[] colors = {0xFF5B8DEF, 0xFF8E7CC3, 0xFF4DB6AC, 0xFFE6A15A};
            String[] names = {"Shaxsiy", "Botlar", "Guruhlar", "Kanallar"};
            RectF oval = new RectF(dp(24), dp(15), dp(124), dp(115));
            float start = -90;
            for (int i = 0; i < 4; i++) {
                paint.setColor(colors[i]);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(14));
                float sweep = 360f * n[i] / total;
                canvas.drawArc(oval, start, sweep, false, paint);
                start += sweep;
                paint.setStyle(Paint.Style.FILL);
                paint.setTextSize(dp(14));
                canvas.drawText(names[i] + ": " + n[i], dp(160), dp(38 + i * 22), paint);
            }
        }
    }
}
