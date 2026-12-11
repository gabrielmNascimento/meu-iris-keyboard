/*
 * Copyright (C) 2026 Latin IME Customizer
 */

package nabu.iris.keyboard.latin;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;

import nabu.iris.keyboard.R;
import nabu.iris.keyboard.latin.utils.InputTypeUtils;

/**
 * Manages the Samsung-style word suggestion / correction bar above the utility toolbar.
 *
 * The bar is always visible while the keyboard is open in a valid text field —
 * it never hides and reappears between words, which would cause flickering.
 * When there are no suggestions (e.g. cursor is after a space) the chips are
 * simply blanked out but the bar stays in place.
 *
 * hide() / showForField() control the bar's gross visibility — called only when
 * switching between field types or opening/closing overlay panels.
 *
 * Matching strategy (in priority order):
 *   1. Exact prefix match — covers normal forward typing.
 *   2. Levenshtein fuzzy match — covers typos ("quadrangkar" → "quadrangular").
 *      Applied for prefixes ≥ 4 chars; max distance scales with word length.
 */
public final class WordSuggestionHelper {

    private static final int MAX_SUGGESTIONS = 3;
    private static final int MAX_PREFIX_LENGTH = 48;
    // Coalesce the paired keypress + onUpdateSelection events into one redraw.
    private static final int DEBOUNCE_MS = 50;

    private static String[] sWords = new String[0];
    private static boolean sLoaded = false;
    private static final Object sLock = new Object();

    private final ClipboardBarController mController;
    private final Context mContext;

    private final View mSuggestionBar;
    private final TextView[] mChips = new TextView[MAX_SUGGESTIONS];
    private final View[] mDividers = new View[MAX_SUGGESTIONS - 1];

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private Runnable mPendingUpdate;

    // Last prefix we computed chips for — skip redraw if unchanged.
    private String mLastPrefix = null;
    // Whether the bar is currently allowed to be shown (valid field, no panel open).
    private boolean mEnabled = false;

    public WordSuggestionHelper(ClipboardBarController controller, View inputView) {
        mController = controller;
        mContext = controller.getContext();

        mSuggestionBar = inputView.findViewById(R.id.word_suggestion_bar);
        mChips[0] = inputView.findViewById(R.id.suggestion_chip_0);
        mChips[1] = inputView.findViewById(R.id.suggestion_chip_1);
        mChips[2] = inputView.findViewById(R.id.suggestion_chip_2);
        mDividers[0] = inputView.findViewById(R.id.suggestion_divider_0);
        mDividers[1] = inputView.findViewById(R.id.suggestion_divider_1);

        ensureWordListLoaded();
    }

    // -------------------------------------------------------------------------
    // Public API

    /**
     * Called after every keypress / cursor move.
     * Schedules a chip refresh without touching bar visibility.
     */
    public void updateSuggestions() {
        if (mPendingUpdate != null) mHandler.removeCallbacks(mPendingUpdate);
        mPendingUpdate = this::doUpdate;
        mHandler.postDelayed(mPendingUpdate, DEBOUNCE_MS);
    }

    /**
     * Show the bar for the current field. Call when the keyboard opens or the
     * field changes. No-op for password / numeric / panel-open states.
     */
    public void showForField() {
        if (mSuggestionBar == null) return;
        if (!isValidField()) {
            hideBar();
            return;
        }
        mEnabled = true;
        mLastPrefix = null; // force chip refresh
        mSuggestionBar.setVisibility(View.VISIBLE);
        updateSuggestions();
    }

    /**
     * Fully hide the bar (panel opened, password field, keyboard hidden, etc.).
     * The bar will not reappear until showForField() is called again.
     */
    public void hide() {
        mEnabled = false;
        cancelPending();
        mLastPrefix = null;
        hideBar();
    }

    public void applyTheming(int accentColor, boolean isDark) {
        if (mSuggestionBar == null) return;

        mSuggestionBar.setBackgroundColor(mController.getKeyboardBackgroundColor());

        int textColor = isDark ? 0xFFEEEEEE : 0xFF222222;
        int dividerColor = isDark ? 0x33FFFFFF : 0x22000000;

        for (TextView chip : mChips) {
            if (chip == null) continue;
            chip.setTextColor(textColor);
            chip.setBackground(makePressedBackground(isDark));
        }
        for (View div : mDividers) {
            if (div != null) div.setBackgroundColor(dividerColor);
        }
    }

    // -------------------------------------------------------------------------
    // Core update — runs after debounce, never touches bar GONE/VISIBLE

    private void doUpdate() {
        mPendingUpdate = null;
        if (!mEnabled || mSuggestionBar == null) return;

        String prefix = getCurrentWordPrefix();

        // Nothing changed — skip redraw entirely.
        if (prefix.equals(mLastPrefix)) return;
        mLastPrefix = prefix;

        if (prefix.length() < 2) {
            clearChips();
            return;
        }

        List<String> suggestions = buildSuggestions(prefix);
        if (suggestions.isEmpty()) {
            clearChips();
            return;
        }

        // Samsung layout: [alt]  [BEST]  [alt]
        String center = suggestions.get(0);
        String left   = suggestions.size() > 1 ? suggestions.get(1) : null;
        String right  = suggestions.size() > 2 ? suggestions.get(2) : null;

        bindChip(mChips[0], left,   prefix);
        bindChip(mChips[1], center, prefix);
        bindChip(mChips[2], right,  prefix);
    }

    /** Blank all chips without hiding the bar. */
    private void clearChips() {
        for (TextView chip : mChips) {
            if (chip == null) continue;
            chip.setText("");
            chip.setOnClickListener(null);
            chip.setClickable(false);
        }
    }

    private void bindChip(TextView chip, String word, String prefix) {
        if (chip == null) return;
        if (word == null) {
            chip.setText("");
            chip.setOnClickListener(null);
            chip.setClickable(false);
        } else {
            chip.setText(word);
            chip.setClickable(true);
            chip.setOnClickListener(v -> commitSuggestion(word));
        }
    }

    private void hideBar() {
        if (mSuggestionBar != null && mSuggestionBar.getVisibility() != View.GONE) {
            mSuggestionBar.setVisibility(View.GONE);
        }
    }

    private void cancelPending() {
        if (mPendingUpdate != null) {
            mHandler.removeCallbacks(mPendingUpdate);
            mPendingUpdate = null;
        }
    }

    // -------------------------------------------------------------------------
    // Matching

    private List<String> buildSuggestions(String prefix) {
        List<String> results = new ArrayList<>(MAX_SUGGESTIONS + 4);

        // Phase 1: prefix matches (frequency-ordered).
        for (String word : sWords) {
            if (word.startsWith(prefix) && !word.equals(prefix)) {
                results.add(word);
                if (results.size() == MAX_SUGGESTIONS) return results;
            }
        }

        // Phase 2: fuzzy edit-distance for typos (prefix ≥ 4 chars only).
        if (prefix.length() >= 4 && results.size() < MAX_SUGGESTIONS) {
            int maxDist = prefix.length() <= 5 ? 1 : 2;
            for (String word : sWords) {
                if (results.contains(word)) continue;
                if (Math.abs(word.length() - prefix.length()) > maxDist + 1) continue;
                if (editDistance(prefix, word) <= maxDist) {
                    results.add(word);
                    if (results.size() == MAX_SUGGESTIONS) break;
                }
            }
        }
        return results;
    }

    private static int editDistance(String a, String b) {
        int la = a.length(), lb = b.length();
        int[] prev = new int[lb + 1];
        int[] curr = new int[lb + 1];
        for (int j = 0; j <= lb; j++) prev[j] = j;
        for (int i = 1; i <= la; i++) {
            curr[0] = i;
            for (int j = 1; j <= lb; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev; prev = curr; curr = tmp;
        }
        return prev[lb];
    }

    // -------------------------------------------------------------------------
    // Field validation

    private boolean isValidField() {
        if (mController.isShown()) return false;
        if (!(mContext instanceof LatinIME)) return false;
        EditorInfo info = ((LatinIME) mContext).getCurrentInputEditorInfo();
        if (info == null) return false;
        int inputType = info.inputType;
        int typeClass = inputType & android.text.InputType.TYPE_MASK_CLASS;
        return !InputTypeUtils.isPasswordInputType(inputType)
                && !InputTypeUtils.isVisiblePasswordInputType(inputType)
                && typeClass != android.text.InputType.TYPE_CLASS_NUMBER
                && typeClass != android.text.InputType.TYPE_CLASS_PHONE
                && typeClass != android.text.InputType.TYPE_CLASS_DATETIME;
    }

    // -------------------------------------------------------------------------
    // Commit

    private void commitSuggestion(String word) {
        if (!(mContext instanceof LatinIME)) return;
        InputConnection conn = ((LatinIME) mContext).getCurrentInputConnection();
        if (conn == null) return;

        String livePrefix = getCurrentWordPrefix();
        conn.beginBatchEdit();
        conn.deleteSurroundingText(livePrefix.length(), 0);
        conn.commitText(word + " ", 1);
        conn.endBatchEdit();

        mLastPrefix = "";
        clearChips();
    }

    // -------------------------------------------------------------------------
    // Input reading

    private String getCurrentWordPrefix() {
        if (!(mContext instanceof LatinIME)) return "";
        InputConnection conn = ((LatinIME) mContext).getCurrentInputConnection();
        if (conn == null) return "";
        CharSequence before = conn.getTextBeforeCursor(MAX_PREFIX_LENGTH, 0);
        if (before == null || before.length() == 0) return "";
        int end = before.length();
        int start = end;
        while (start > 0 && Character.isLetter(before.charAt(start - 1))) start--;
        return before.subSequence(start, end).toString().toLowerCase(java.util.Locale.ENGLISH);
    }

    // -------------------------------------------------------------------------
    // Theming

    private android.graphics.drawable.Drawable makePressedBackground(boolean isDark) {
        android.graphics.drawable.StateListDrawable sl = new android.graphics.drawable.StateListDrawable();
        sl.addState(new int[]{android.R.attr.state_pressed},
                new android.graphics.drawable.ColorDrawable(isDark ? 0x28FFFFFF : 0x18000000));
        sl.addState(new int[]{},
                new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        return sl;
    }

    // -------------------------------------------------------------------------
    // Word list

    private void ensureWordListLoaded() {
        if (sLoaded) return;
        synchronized (sLock) {
            if (sLoaded) return;
            List<String> tmp = new ArrayList<>(12000);
            try {
                InputStream is = mContext.getAssets().open("english_words.txt");
                BufferedReader reader = new BufferedReader(new InputStreamReader(is, "UTF-8"));
                String line;
                while ((line = reader.readLine()) != null) {
                    String w = line.trim().toLowerCase(java.util.Locale.ENGLISH);
                    if (!w.isEmpty() && !tmp.contains(w)) tmp.add(w);
                }
                reader.close();
            } catch (IOException ignored) {}
            sWords = tmp.toArray(new String[0]);
            sLoaded = true;
        }
    }
}
