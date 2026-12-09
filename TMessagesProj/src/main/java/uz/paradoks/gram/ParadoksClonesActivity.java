package uz.paradoks.gram;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.graphics.ColorUtils;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.util.ArrayList;
import java.util.Locale;

/**
 * "Klonlangan chatlar": one clean list for the clone that is running now and for the finished, stopped and failed ones.
 * Every clone is a card with its status, a progress bar and the buttons that fit its state. While a clone is running the
 * card updates by itself (only the changed card is redrawn, so the list never flickers or closes).
 */
public class ParadoksClonesActivity extends BaseFragment {

    private static final int MENU_STOP = 1;
    private static final int MENU_CLEAR = 2;
    private static final long REFRESH_MS = 600;

    private static final int TYPE_HEADER = 0;
    private static final int TYPE_CARD = 1;

    private final ArrayList<ParadoksClone.Record> rows = new ArrayList<>();
    private ArrayList<String> keys = new ArrayList<>();
    private String headerText = "";
    private RecyclerListView listView;
    private Adapter adapter;
    private TextView empty;
    private boolean alive;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!alive) {
                return;
            }
            refresh(false);
            AndroidUtilities.runOnUIThread(this, REFRESH_MS);
        }
    };

    @Override
    public boolean onFragmentCreate() {
        alive = true;
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        alive = false;
        AndroidUtilities.cancelRunOnUIThread(ticker);
        super.onFragmentDestroy();
    }

    @Override
    public void onResume() {
        super.onResume();
        alive = true;
        AndroidUtilities.cancelRunOnUIThread(ticker);
        AndroidUtilities.runOnUIThread(ticker);
    }

    @Override
    public void onPause() {
        super.onPause();
        AndroidUtilities.cancelRunOnUIThread(ticker);
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Klonlangan chatlar");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_STOP) {
                    if (ParadoksClone.isRunning()) {
                        ParadoksClone.stopActive();
                        refresh(false);
                    }
                } else if (id == MENU_CLEAR) {
                    confirmClear();
                }
            }
        });
        ActionBarMenu menu = actionBar.createMenu();
        ActionBarMenuItem other = menu.addItem(0, R.drawable.ic_ab_other);
        other.addSubItem(MENU_STOP, R.drawable.msg_cancel, "Faol klonni to'xtatish");
        other.addSubItem(MENU_CLEAR, R.drawable.msg_delete, "Tugaganlarni tozalash");

        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        fragmentView = root;

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setClipToPadding(false);
        listView.setPadding(0, 0, 0, dp(16));
        listView.setAdapter(adapter = new Adapter(context));
        root.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        empty = new TextView(context);
        empty.setText("Hali chat klon qilinmagan.\n\nChat menyusidagi \"Chatni klon qilish\" tugmasini bosing: klon fonda ishlaydi va holati shu yerda ko'rinadi.");
        empty.setGravity(Gravity.CENTER);
        empty.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        empty.setTextSize(15);
        empty.setPadding(dp(32), 0, dp(32), 0);
        root.addView(empty, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        refresh(true);
        return fragmentView;
    }

    // ------------------------------------------------------------------ data

    private static String keyOf(ParadoksClone.Record r, String live) {
        boolean running = "running".equals(r.status);
        return r.id + "|" + r.status + "|" + r.forwarded + "|" + r.failed + "|" + r.total + "|" + r.chatId + "|" + r.note
                + (running ? "|" + live : "");
    }

    private void refresh(boolean force) {
        ArrayList<ParadoksClone.Record> fresh = ParadoksClone.history();
        String live = ParadoksClone.progressText();
        ArrayList<String> newKeys = new ArrayList<>();
        for (ParadoksClone.Record r : fresh) {
            newKeys.add(keyOf(r, live));
        }
        boolean sameShape = fresh.size() == rows.size();
        if (sameShape) {
            for (int i = 0; i < fresh.size(); i++) {
                if (rows.get(i).id != fresh.get(i).id) {
                    sameShape = false;
                    break;
                }
            }
        }
        ArrayList<String> old = keys;
        rows.clear();
        rows.addAll(fresh);
        keys = newKeys;

        int active = 0;
        for (ParadoksClone.Record r : fresh) {
            if ("running".equals(r.status)) {
                active++;
            }
        }
        String header = fresh.size() + " ta klon" + (active > 0 ? "  •  " + active + " tasi ishlayapti" : "");
        boolean headerChanged = !header.equals(headerText);
        headerText = header;

        if (adapter != null) {
            if (!sameShape || force) {
                adapter.notifyDataSetChanged();
            } else {
                if (headerChanged && !rows.isEmpty()) {
                    adapter.notifyItemChanged(0);
                }
                for (int i = 0; i < newKeys.size(); i++) {
                    if (!newKeys.get(i).equals(old.get(i))) {
                        adapter.notifyItemChanged(i + 1);
                    }
                }
            }
        }
        if (empty != null) {
            empty.setVisibility(rows.isEmpty() ? View.VISIBLE : View.GONE);
        }
    }

    // ------------------------------------------------------------------ actions

    private void openChat(ParadoksClone.Record r) {
        if (r.chatId == 0) {
            return;
        }
        Bundle args = new Bundle();
        args.putLong("chat_id", r.chatId);
        presentFragment(new ChatActivity(args));
    }

    private void confirmRemove(ParadoksClone.Record r) {
        if (getParentActivity() == null) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Ro'yxatdan olib tashlash");
        builder.setMessage("\"" + r.title + "\" shu ro'yxatdan olib tashlanadi. Guruhning o'zi Telegramda qoladi.");
        builder.setPositiveButton("Olib tashlash", (d, w) -> {
            ParadoksClone.remove(r.id);
            refresh(false);
        });
        builder.setNegativeButton("Bekor qilish", null);
        showDialog(builder.create());
    }

    private void confirmClear() {
        if (getParentActivity() == null) {
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("Tugaganlarni tozalash");
        builder.setMessage("Tayyor, to'xtatilgan va xatoli klonlar ro'yxatdan olib tashlanadi (faol klon qoladi). Guruhlarning o'zi Telegramda qoladi.");
        builder.setPositiveButton("Tozalash", (d, w) -> {
            ParadoksClone.clearFinished();
            refresh(false);
        });
        builder.setNegativeButton("Bekor qilish", null);
        showDialog(builder.create());
    }

    // ------------------------------------------------------------------ views

    private static String n(int value) {
        return String.format(Locale.US, "%,d", value).replace(',', ' ');
    }

    /** Thin rounded progress bar. */
    private static final class BarView extends View {
        private final Paint back = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint front = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private float fraction;

        BarView(Context context) {
            super(context);
        }

        void set(float fraction, int color) {
            this.fraction = Math.max(0f, Math.min(1f, fraction));
            front.setColor(color);
            back.setColor(ColorUtils.setAlphaComponent(color, 40));
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float h = getHeight();
            rect.set(0, 0, getWidth(), h);
            canvas.drawRoundRect(rect, h / 2f, h / 2f, back);
            if (fraction > 0f) {
                rect.set(0, 0, Math.max(h, getWidth() * fraction), h);
                canvas.drawRoundRect(rect, h / 2f, h / 2f, front);
            }
        }
    }

    private TextView button(Context context, String text) {
        TextView view = new TextView(context);
        view.setText(text);
        view.setTextSize(14);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(14), dp(8), dp(14), dp(8));
        view.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4));
        view.setBackground(Theme.createSelectorDrawable(ColorUtils.setAlphaComponent(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4), 40), 7));
        return view;
    }

    /** One clone as a card. */
    private final class CardView extends LinearLayout {
        final TextView title;
        final TextView chip;
        final TextView source;
        final BarView bar;
        final TextView counts;
        final LinearLayout buttons;
        final TextView open;
        final TextView stop;
        final TextView remove;
        ParadoksClone.Record record;

        CardView(Context context) {
            super(context);
            setOrientation(VERTICAL);
            setPadding(dp(16), dp(14), dp(16), dp(6));
            setBackground(Theme.createRoundRectDrawable(dp(14), Theme.getColor(Theme.key_windowBackgroundWhite)));

            LinearLayout top = new LinearLayout(context);
            top.setOrientation(HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            title = new TextView(context);
            title.setTextSize(16);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            top.addView(title, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));
            chip = new TextView(context);
            chip.setTextSize(12);
            chip.setTypeface(Typeface.DEFAULT_BOLD);
            chip.setSingleLine(true);
            chip.setPadding(dp(10), dp(3), dp(10), dp(3));
            top.addView(chip, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            addView(top, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

            source = new TextView(context);
            source.setTextSize(13);
            source.setSingleLine(true);
            source.setEllipsize(TextUtils.TruncateAt.END);
            source.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            addView(source, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 3, 0, 0));

            bar = new BarView(context);
            addView(bar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 6, 0, 12, 0, 0));

            counts = new TextView(context);
            counts.setTextSize(13);
            counts.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            addView(counts, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

            buttons = new LinearLayout(context);
            buttons.setOrientation(HORIZONTAL);
            buttons.setGravity(Gravity.END);
            open = button(context, "Ochish");
            stop = button(context, "To'xtatish");
            remove = button(context, "Olib tashlash");
            buttons.addView(open);
            buttons.addView(stop);
            buttons.addView(remove);
            addView(buttons, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, -8, 0));

            open.setOnClickListener(v -> {
                if (record != null) {
                    openChat(record);
                }
            });
            stop.setOnClickListener(v -> {
                ParadoksClone.stopActive();
                refresh(false);
            });
            remove.setOnClickListener(v -> {
                if (record != null) {
                    confirmRemove(record);
                }
            });
            setOnClickListener(v -> {
                if (record != null) {
                    openChat(record);
                }
            });
        }

        void bind(ParadoksClone.Record r) {
            record = r;
            boolean running = "running".equals(r.status);
            int color;
            String label;
            switch (r.status) {
                case "running":
                    color = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4);
                    label = "Davom etmoqda";
                    break;
                case "done":
                    color = Theme.getColor(Theme.key_windowBackgroundWhiteGreenText2);
                    label = "Tayyor";
                    break;
                case "error":
                    color = Theme.getColor(Theme.key_text_RedRegular);
                    label = "Xato";
                    break;
                default:
                    color = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText2);
                    label = "To'xtatilgan";
                    break;
            }
            title.setText(r.title == null || r.title.isEmpty() ? "Klon" : r.title);
            chip.setText(label);
            chip.setTextColor(color);
            chip.setBackground(Theme.createRoundRectDrawable(dp(10), ColorUtils.setAlphaComponent(color, 36)));
            source.setText("Manba: " + (r.source == null || r.source.isEmpty() ? "?" : r.source));

            int done = r.forwarded + r.failed;
            float fraction = r.total > 0 ? done / (float) r.total : ("done".equals(r.status) ? 1f : 0f);
            bar.set(fraction, color);
            String pct = r.total > 0 ? " (" + (done * 100 / r.total) + "%)" : "";
            String text;
            switch (r.status) {
                case "running": {
                    String live = ParadoksClone.progressText();
                    if (r.total > 0) {
                        text = n(done) + " / " + n(r.total) + " xabar" + pct;
                    } else {
                        text = live == null || live.isEmpty() ? "Boshlanmoqda..." : live;
                    }
                    break;
                }
                case "done":
                    text = n(r.forwarded) + " ta xabar klon qilindi" + (r.failed > 0 ? "  •  " + n(r.failed) + " tasi o'tmadi" : "");
                    break;
                case "error":
                    text = (r.note == null || r.note.isEmpty() ? "Noma'lum xato" : r.note) + (r.total > 0 ? "\n" + n(done) + " / " + n(r.total) + " xabar o'tgan" : "");
                    break;
                default:
                    text = r.total > 0 ? n(done) + " / " + n(r.total) + " xabar o'tgan" + pct : "Guruh yaratilmasdan to'xtatilgan";
                    break;
            }
            counts.setText(text);
            open.setVisibility(r.chatId != 0 ? View.VISIBLE : View.GONE);
            stop.setVisibility(running ? View.VISIBLE : View.GONE);
            remove.setVisibility(running ? View.GONE : View.VISIBLE);
        }
    }

    private class Adapter extends RecyclerListView.SelectionAdapter {
        private final Context context;

        Adapter(Context context) {
            this.context = context;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return false; // the card handles its own clicks
        }

        @Override
        public int getItemCount() {
            return rows.isEmpty() ? 0 : rows.size() + 1;
        }

        @Override
        public int getItemViewType(int position) {
            return position == 0 ? TYPE_HEADER : TYPE_CARD;
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            if (viewType == TYPE_HEADER) {
                TextView header = new TextView(context);
                header.setTextSize(13);
                header.setTypeface(Typeface.DEFAULT_BOLD);
                header.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
                header.setPadding(dp(20), dp(16), dp(20), dp(8));
                header.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return new RecyclerListView.Holder(header);
            }
            FrameLayout wrap = new FrameLayout(context);
            wrap.setPadding(dp(12), dp(5), dp(12), dp(5));
            wrap.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            wrap.addView(new CardView(context), LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            return new RecyclerListView.Holder(wrap);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            if (position == 0) {
                ((TextView) holder.itemView).setText(headerText);
            } else {
                ((CardView) ((FrameLayout) holder.itemView).getChildAt(0)).bind(rows.get(position - 1));
            }
        }
    }
}
