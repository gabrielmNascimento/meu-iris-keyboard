/*
 * Copyright (C) 2026 Latin IME Customizer
 */

package nabu.iris.keyboard.latin;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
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
 * Manages the word-completion suggestion bar shown above the utility toolbar.
 *
 * Uses a simple prefix-search over a frequency-ordered English word list loaded
 * from assets. Words appear in the order they appear in the file (most common first).
 * Tapping a chip replaces the current partial word in the editor.
 */
public final class WordSuggestionHelper {

    private static final int MAX_SUGGESTIONS = 3;
    private static final int MAX_PREFIX_LENGTH = 32;

    // Loaded once, shared across all instances.
    private static final List<String> sWordList = new ArrayList<>(12000);
    private static boolean sLoaded = false;

    private final ClipboardBarController mController;
    private final Context mContext;

    private final View mSuggestionBar;
    private final TextView[] mChips = new TextView[MAX_SUGGESTIONS];

    // -------------------------------------------------------------------------

    public WordSuggestionHelper(ClipboardBarController controller, View inputView) {
        mController = controller;
        mContext = controller.getContext();

        mSuggestionBar = inputView.findViewById(R.id.word_suggestion_bar);
        mChips[0] = inputView.findViewById(R.id.suggestion_chip_0);
        mChips[1] = inputView.findViewById(R.id.suggestion_chip_1);
        mChips[2] = inputView.findViewById(R.id.suggestion_chip_2);

        ensureWordListLoaded();
    }

    // -------------------------------------------------------------------------
    // Public API

    /**
     * Called after every key press / cursor move from LatinIME.
     * Reads the word currently being typed and updates the chip bar.
     */
    public void updateSuggestions() {
        if (mSuggestionBar == null) return;

        if (!shouldShowSuggestions()) {
            hide();
            return;
        }

        String prefix = getCurrentWordPrefix();
        if (prefix.length() < 2) {
            hide();
            return;
        }

        List<String> suggestions = findSuggestions(prefix);
        if (suggestions.isEmpty()) {
            hide();
            return;
        }

        for (int i = 0; i < MAX_SUGGESTIONS; i++) {
            if (mChips[i] == null) continue;
            if (i < suggestions.size()) {
                final String word = suggestions.get(i);
                mChips[i].setText(word);
                mChips[i].setVisibility(View.VISIBLE);
                mChips[i].setOnClickListener(v -> commitSuggestion(word, prefix));
            } else {
                mChips[i].setVisibility(View.GONE);
            }
        }
        mSuggestionBar.setVisibility(View.VISIBLE);
    }

    public void hide() {
        if (mSuggestionBar != null) {
            mSuggestionBar.setVisibility(View.GONE);
        }
    }

    public void applyTheming(int accentColor, boolean isDark) {
        if (mSuggestionBar == null) return;

        mSuggestionBar.setBackgroundColor(mController.getKeyboardBackgroundColor());

        for (TextView chip : mChips) {
            if (chip == null) continue;

            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.RECTANGLE);
            bg.setCornerRadius(mController.dpToPx(16));
            bg.setColor(mController.getTranslucentColor(accentColor, 18));
            bg.setStroke(mController.dpToPx(1), mController.getTranslucentColor(accentColor, 40));

            GradientDrawable mask = new GradientDrawable();
            mask.setShape(GradientDrawable.RECTANGLE);
            mask.setCornerRadius(mController.dpToPx(16));
            mask.setColor(0xFFFFFFFF);

            RippleDrawable ripple = new RippleDrawable(
                    ColorStateList.valueOf(mController.getTranslucentColor(accentColor, 50)),
                    bg, mask);
            chip.setBackground(ripple);
            chip.setTextColor(isDark ? 0xFFFFFFFF : 0xFF1C1B1F);
        }
    }

    // -------------------------------------------------------------------------
    // Private helpers

    private boolean shouldShowSuggestions() {
        // Hide when any overlay panel is open.
        if (mController.isShown()) return false;

        // Hide for password / numeric fields.
        if (mContext instanceof LatinIME) {
            LatinIME ime = (LatinIME) mContext;
            EditorInfo info = ime.getCurrentInputEditorInfo();
            if (info == null) return false;
            int inputType = info.inputType;
            int typeClass = inputType & android.text.InputType.TYPE_MASK_CLASS;
            if (InputTypeUtils.isPasswordInputType(inputType)
                    || InputTypeUtils.isVisiblePasswordInputType(inputType)
                    || typeClass == android.text.InputType.TYPE_CLASS_NUMBER
                    || typeClass == android.text.InputType.TYPE_CLASS_PHONE
                    || typeClass == android.text.InputType.TYPE_CLASS_DATETIME) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns the word fragment immediately before the cursor (letters only, no spaces).
     */
    private String getCurrentWordPrefix() {
        if (!(mContext instanceof LatinIME)) return "";
        LatinIME ime = (LatinIME) mContext;
        InputConnection conn = ime.getCurrentInputConnection();
        if (conn == null) return "";

        CharSequence before = conn.getTextBeforeCursor(MAX_PREFIX_LENGTH, 0);
        if (before == null || before.length() == 0) return "";

        // Walk backwards to find the start of the current word.
        int end = before.length();
        int start = end;
        while (start > 0 && Character.isLetter(before.charAt(start - 1))) {
            start--;
        }
        String word = before.subSequence(start, end).toString();
        return word.toLowerCase(java.util.Locale.ENGLISH);
    }

    private List<String> findSuggestions(String prefix) {
        List<String> results = new ArrayList<>(MAX_SUGGESTIONS);
        for (String word : sWordList) {
            if (word.startsWith(prefix) && !word.equals(prefix)) {
                results.add(word);
                if (results.size() == MAX_SUGGESTIONS) break;
            }
        }
        return results;
    }

    /**
     * Replaces the current partial word in the editor with the chosen suggestion.
     */
    private void commitSuggestion(String word, String prefix) {
        if (!(mContext instanceof LatinIME)) return;
        LatinIME ime = (LatinIME) mContext;
        InputConnection conn = ime.getCurrentInputConnection();
        if (conn == null) return;

        // Delete the prefix characters already typed, then commit the full word + space.
        conn.beginBatchEdit();
        conn.deleteSurroundingText(prefix.length(), 0);
        conn.commitText(word + " ", 1);
        conn.endBatchEdit();

        hide();
    }

    private void ensureWordListLoaded() {
        if (sLoaded) return;
        synchronized (sWordList) {
            if (sLoaded) return;
            try {
                InputStream is = mContext.getAssets().open("english_words.txt");
                BufferedReader reader = new BufferedReader(new InputStreamReader(is, "UTF-8"));
                String line;
                while ((line = reader.readLine()) != null) {
                    String w = line.trim().toLowerCase(java.util.Locale.ENGLISH);
                    if (!w.isEmpty() && !sWordList.contains(w)) {
                        sWordList.add(w);
                    }
                }
                reader.close();
            } catch (IOException e) {
                // Silently degrade — suggestions just won't appear.
            }
            sLoaded = true;
        }
    }
}
