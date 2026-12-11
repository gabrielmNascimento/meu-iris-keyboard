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
 * Layout: three equal-weight TextViews filling the full bar height, separated by thin
 * dividers. The center chip shows the best completion/correction; left and right show
 * alternatives. Tapping any chip replaces the current partial word.
 *
 * Matching strategy (in priority order):
 *   1. Exact prefix match — fastest, covers normal typing.
 *   2. Fuzzy edit-distance match — covers typos like "quadrangkar" → "quadrangular".
 *      Only applied for prefixes ≥ 4 chars; max distance scales with word length.
 */
public final class WordSuggestionHelper {

    private static final int MAX_SUGGESTIONS = 3;
    private static final int MAX_PREFIX_LENGTH = 48;
    // Debounce: coalesce rapid keypress + selection-update pairs into one update.
    private static final int DEBOUNCE_MS = 60;

    // Loaded once into a plain array for fast iteration.
    private static String[] sWords = new String[0];
    private static boolean sLoaded = false;
    private static final Object sLock = new Object();

    private final ClipboardBarController mController;
    private final Context mContext;

    private final View mSuggestionBar;
    private final TextView[] mChips = new TextView[MAX_SUGGESTIONS];
    private final View[] mDividers = new View[MAX_SUGGESTIONS - 1];

    // Debounce state
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private Runnable mPendingUpdate;

    // Track last-shown prefix so we avoid redundant redraws.
    private String mLastPrefix = "";
    // Track last committed prefix length for safe replacement.
    private int mLastCommitPrefixLen = 0;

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

    /** Schedule a suggestion refresh. Multiple rapid calls collapse into one. */
    public void updateSuggestions() {
        if (mPendingUpdate != null) {
            mHandler.removeCallbacks(mPendingUpdate);
        }
        mPendingUpdate = this::doUpdate;
        mHandler.postDelayed(mPendingUpdate, DEBOUNCE_MS);
    }

    public void hide() {
        if (mPendingUpdate != null) {
            mHandler.removeCallbacks(mPendingUpdate);
            mPendingUpdate = null;
        }
        mLastPrefix = "";
        if (mSuggestionBar != null) {
            mSuggestionBar.setVisibility(View.GONE);
        }
    }

    public void applyTheming(int accentColor, boolean isDark) {
        if (mSuggestionBar == null) return;

        int bgColor = mController.getKeyboardBackgroundColor();
        mSuggestionBar.setBackgroundColor(bgColor);

        int textColor = isDark ? 0xFFEEEEEE : 0xFF222222;
        int dividerColor = isDark ? 0x33FFFFFF : 0x22000000;

        for (int i = 0; i < mChips.length; i++) {
            TextView chip = mChips[i];
            if (chip == null) continue;
            chip.setTextColor(textColor);
            chip.setBackground(makePressedBackground(isDark));
        }
        for (View div : mDividers) {
            if (div != null) div.setBackgroundColor(dividerColor);
        }
    }

    // -------------------------------------------------------------------------
    // Core update logic (runs after debounce)

    private void doUpdate() {
        mPendingUpdate = null;
        if (mSuggestionBar == null) return;

        if (!shouldShowSuggestions()) {
            setBarVisible(false);
            return;
        }

        String prefix = getCurrentWordPrefix();

        // No change — do nothing (prevents flicker from paired events).
        if (prefix.equals(mLastPrefix)) return;
        mLastPrefix = prefix;

        if (prefix.length() < 2) {
            setBarVisible(false);
            return;
        }

        List<String> suggestions = buildSuggestions(prefix);
        if (suggestions.isEmpty()) {
            setBarVisible(false);
            return;
        }

        // Rotate so the best match (index 0) goes to the center chip (index 1),
        // matching Samsung's layout: [alt] [best] [alt].
        String center = suggestions.get(0);
        String left   = suggestions.size() > 1 ? suggestions.get(1) : null;
        String right  = suggestions.size() > 2 ? suggestions.get(2) : null;

        bindChip(mChips[0], left,   prefix);
        bindChip(mChips[1], center, prefix);
        bindChip(mChips[2], right,  prefix);

        setBarVisible(true);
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
            chip.setOnClickListener(v -> commitSuggestion(word, prefix));
        }
    }

    private void setBarVisible(boolean visible) {
        if (mSuggestionBar == null) return;
        int want = visible ? View.VISIBLE : View.GONE;
        if (mSuggestionBar.getVisibility() != want) {
            mSuggestionBar.setVisibility(want);
        }
    }

    // -------------------------------------------------------------------------
    // Matching

    private List<String> buildSuggestions(String prefix) {
        // Phase 1: prefix matches (fast, ordered by frequency).
        List<String> results = new ArrayList<>(MAX_SUGGESTIONS + 4);
        for (String word : sWords) {
            if (word.startsWith(prefix) && !word.equals(prefix)) {
                results.add(word);
                if (results.size() == MAX_SUGGESTIONS) return results;
            }
        }

        // Phase 2: fuzzy fallback (only for longer prefixes to avoid noise).
        if (prefix.length() >= 4 && results.size() < MAX_SUGGESTIONS) {
            int maxDist = prefix.length() <= 5 ? 1 : 2;
            for (String word : sWords) {
                if (results.contains(word)) continue;
                // Only compare against words of similar length.
                if (Math.abs(word.length() - prefix.length()) > maxDist + 1) continue;
                if (editDistance(prefix, word) <= maxDist) {
                    results.add(word);
                    if (results.size() == MAX_SUGGESTIONS) break;
                }
            }
        }
        return results;
    }

    /**
     * Standard Levenshtein distance, bailed out early once distance exceeds maxDist.
     */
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
    // Input helpers

    private boolean shouldShowSuggestions() {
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

    private String getCurrentWordPrefix() {
        if (!(mContext instanceof LatinIME)) return "";
        InputConnection conn = ((LatinIME) mContext).getCurrentInputConnection();
        if (conn == null) return "";
        CharSequence before = conn.getTextBeforeCursor(MAX_PREFIX_LENGTH, 0);
        if (before == null || before.length() == 0) return "";
        int end = before.length();
        int start = end;
        while (start > 0 && Character.isLetter(before.charAt(start - 1))) {
            start--;
        }
        return before.subSequence(start, end).toString().toLowerCase(java.util.Locale.ENGLISH);
    }

    private void commitSuggestion(String word, String prefix) {
        if (!(mContext instanceof LatinIME)) return;
        InputConnection conn = ((LatinIME) mContext).getCurrentInputConnection();
        if (conn == null) return;

        // Re-read the live prefix at commit time to handle rapid typing.
        String livePrefix = getCurrentWordPrefix();
        int deleteLen = livePrefix.length();

        conn.beginBatchEdit();
        conn.deleteSurroundingText(deleteLen, 0);
        conn.commitText(word + " ", 1);
        conn.endBatchEdit();

        mLastPrefix = "";
        hide();
    }

    // -------------------------------------------------------------------------
    // Theming helper

    private android.graphics.drawable.Drawable makePressedBackground(boolean isDark) {
        android.graphics.drawable.StateListDrawable sl = new android.graphics.drawable.StateListDrawable();
        android.graphics.drawable.ColorDrawable pressed = new android.graphics.drawable.ColorDrawable(
                isDark ? 0x28FFFFFF : 0x18000000);
        android.graphics.drawable.ColorDrawable normal = new android.graphics.drawable.ColorDrawable(
                android.graphics.Color.TRANSPARENT);
        sl.addState(new int[]{android.R.attr.state_pressed}, pressed);
        sl.addState(new int[]{}, normal);
        return sl;
    }

    // -------------------------------------------------------------------------
    // Word list loading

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
                    if (!w.isEmpty() && !tmp.contains(w)) {
                        tmp.add(w);
                    }
                }
                reader.close();
            } catch (IOException e) {
                // Degrade silently.
            }
            sWords = tmp.toArray(new String[0]);
            sLoaded = true;
        }
    }
}
