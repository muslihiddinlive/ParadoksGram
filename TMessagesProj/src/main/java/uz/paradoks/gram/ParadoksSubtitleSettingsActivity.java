package uz.paradoks.gram;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.Paint.ColorPickerBottomSheet;
import org.telegram.ui.Components.Paint.PaintTypeface;
import org.telegram.ui.Components.Paint.Views.EditTextOutline;
import org.telegram.ui.Components.RecyclerListView;

import java.util.List;

/** Subtitr rangi, shrifti, foni va boshqalari, jonli namuna bilan. */
public class ParadoksSubtitleSettingsActivity extends BaseFragment {

    private static final int TEXT_COLOR = 0, BG_COLOR = 1, BG_ALPHA = 2, SIZE = 3, FONT = 4,
            HIGHLIGHT = 5, HIGHLIGHT_COLOR = 6, SHADOW = 7, POSITION = 8, LEAD = 9, RESET = 10, INFO = 11, COUNT = 12;

    private static final int[] ALPHAS = {0, 25, 50, 75, 100};
    private static final int[] LEADS = {0, 300, 700, 1000, 1500};
    private static final int[] SIZES = {12, 14, 16, 19, 22, 26};
    private static final String SAMPLE = "Subtitr namunasi shunday ko'rinadi";

    private EditTextOutline preview;
    private RecyclerListView listView;
    private Adapter adapter;

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setTitle("Subtitr ko'rinishi");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) finishFragment();
            }
        });

        final LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));

        // video o'rnida: yorug' va qorong'i joyi bor fon
        final FrameLayout video = new FrameLayout(context);
        video.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0xff8ec5fc, 0xff3a4a6b, 0xff101010}));
        preview = new EditTextOutline(context);
        preview.setBackgroundColor(Color.TRANSPARENT);
        preview.setPadding(dp(7), dp(7), dp(7), dp(7));
        preview.setEnabled(false);
        preview.setFocusable(false);
        preview.setGravity(Gravity.CENTER);
        preview.setTallFrame(true);
        preview.setText(SAMPLE);
        video.addView(preview, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER, 16, 0, 16, 0));
        layout.addView(video, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 180));

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context));
        listView.setAdapter(adapter = new Adapter(context));
        listView.setOnItemClickListener((view, position) -> onClick(position));
        layout.addView(listView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        update();
        fragmentView = layout;
        return fragmentView;
    }

    private void update() {
        ParadoksSubtitles.apply(preview);
        // ikkinchi so'z "aytilayotgan" bo'lib turadi
        final int start = SAMPLE.indexOf(' ') + 1, end = SAMPLE.indexOf(' ', start);
        preview.setSpokenWords(ParadoksSubtitles.highlight() ? new int[]{start, end, 0, 1000} : null);
        preview.setSpokenTime(500);
        preview.requestLayout();
        adapter.notifyDataSetChanged();
    }

    private void onClick(int row) {
        switch (row) {
            case TEXT_COLOR:
                pickColor(ParadoksSubtitles.textColor(), ParadoksSubtitles::setTextColor);
                break;
            case BG_COLOR:
                pickColor(ParadoksSubtitles.bgColor(), ParadoksSubtitles::setBgColor);
                break;
            case HIGHLIGHT_COLOR:
                pickColor(ParadoksSubtitles.highlightColor() == 0 ? ParadoksSubtitles.textColor() : ParadoksSubtitles.highlightColor(), ParadoksSubtitles::setHighlightColor);
                break;
            case BG_ALPHA: {
                final CharSequence[] names = new CharSequence[ALPHAS.length];
                for (int i = 0; i < ALPHAS.length; i++) names[i] = alphaName(ALPHAS[i]);
                choose("Fon shaffofligi", names, i -> ParadoksSubtitles.setBgAlpha(ALPHAS[i]));
                break;
            }
            case SIZE: {
                final CharSequence[] names = new CharSequence[SIZES.length];
                for (int i = 0; i < SIZES.length; i++) names[i] = String.valueOf(SIZES[i]);
                choose("Matn o'lchami", names, i -> ParadoksSubtitles.setSize(SIZES[i]));
                break;
            }
            case FONT: {
                final List<PaintTypeface> fonts = PaintTypeface.get();
                final CharSequence[] names = new CharSequence[fonts.size() + 1];
                names[0] = "Standart";
                for (int i = 0; i < fonts.size(); i++) names[i + 1] = fonts.get(i).getName();
                choose("Shrift", names, i -> ParadoksSubtitles.setFont(i == 0 ? "" : fonts.get(i - 1).getKey()));
                break;
            }
            case HIGHLIGHT:
                ParadoksSubtitles.setHighlight(!ParadoksSubtitles.highlight());
                update();
                break;
            case SHADOW:
                ParadoksSubtitles.setShadow(!ParadoksSubtitles.shadow());
                update();
                break;
            case POSITION:
                ParadoksSubtitles.setOnTop(!ParadoksSubtitles.onTop());
                update();
                break;
            case LEAD: {
                final CharSequence[] names = new CharSequence[LEADS.length];
                for (int i = 0; i < LEADS.length; i++) names[i] = leadName(LEADS[i]);
                choose("Oldindan chiqishi", names, i -> ParadoksSubtitles.setLeadMs(LEADS[i]));
                break;
            }
            case RESET:
                ParadoksSubtitles.reset();
                update();
                break;
        }
    }

    private void pickColor(int current, Utilities.Callback<Integer> save) {
        new ColorPickerBottomSheet(getParentActivity(), null)
                .setColor(current)
                .setColorListener(color -> {
                    save.run(color);
                    update();
                })
                .show();
    }

    private void choose(String title, CharSequence[] names, Utilities.Callback<Integer> save) {
        final AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle(title);
        builder.setItems(names, (dialog, i) -> {
            save.run(i);
            update();
        });
        showDialog(builder.create());
    }

    private static String alphaName(int alpha) {
        return alpha == 0 ? "Fonsiz" : alpha + "%";
    }

    private static String leadName(int ms) {
        return ms == 0 ? "Aytilganda" : ms / 1000f + " soniya oldin";
    }

    private static String hex(int color) {
        return String.format("#%06X", color & 0xffffff);
    }

    private static String fontName() {
        final PaintTypeface font = PaintTypeface.find(ParadoksSubtitles.font());
        return font == null ? "Standart" : font.getName();
    }

    private class Adapter extends RecyclerListView.SelectionAdapter {

        private final Context context;

        Adapter(Context context) {
            this.context = context;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return holder.getItemViewType() == 0;
        }

        @Override
        public int getItemCount() {
            return COUNT;
        }

        @Override
        public int getItemViewType(int position) {
            return position == INFO ? 1 : 0;
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            final View view;
            if (viewType == 0) {
                view = new TextSettingsCell(context);
                view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            } else {
                view = new TextInfoPrivacyCell(context);
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            if (position == INFO) {
                ((TextInfoPrivacyCell) holder.itemView).setText("Video ustidagi subtitrga va \"Subtitr bilan saqlash\"ga qo'llanadi.");
                return;
            }
            final TextSettingsCell cell = (TextSettingsCell) holder.itemView;
            switch (position) {
                case TEXT_COLOR:
                    cell.setTextAndValue("Matn rangi", hex(ParadoksSubtitles.textColor()), true);
                    break;
                case BG_COLOR:
                    cell.setTextAndValue("Fon rangi", hex(ParadoksSubtitles.bgColor()), true);
                    break;
                case BG_ALPHA:
                    cell.setTextAndValue("Fon shaffofligi", alphaName(ParadoksSubtitles.bgAlpha()), true);
                    break;
                case SIZE:
                    cell.setTextAndValue("Matn o'lchami", String.valueOf(ParadoksSubtitles.size()), true);
                    break;
                case FONT:
                    cell.setTextAndValue("Shrift", fontName(), true);
                    break;
                case HIGHLIGHT:
                    cell.setTextAndValue("Aytilayotgan so'zni belgilash", ParadoksSubtitles.highlight() ? "Yoniq" : "O'chiq", true);
                    break;
                case HIGHLIGHT_COLOR:
                    cell.setTextAndValue("Belgilash rangi", ParadoksSubtitles.highlightColor() == 0 ? "Matn rangida" : hex(ParadoksSubtitles.highlightColor()), true);
                    break;
                case SHADOW:
                    cell.setTextAndValue("Matn soyasi", ParadoksSubtitles.shadow() ? "Yoniq" : "O'chiq", true);
                    break;
                case POSITION:
                    cell.setTextAndValue("Joylashuvi", ParadoksSubtitles.onTop() ? "Yuqorida" : "Pastda", true);
                    break;
                case LEAD:
                    cell.setTextAndValue("Oldindan chiqishi", leadName(ParadoksSubtitles.leadMs()), true);
                    break;
                default:
                    cell.setText("Standart holatga qaytarish", false);
                    break;
            }
        }
    }
}
