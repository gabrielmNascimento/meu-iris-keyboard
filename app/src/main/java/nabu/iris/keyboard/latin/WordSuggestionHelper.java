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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import nabu.iris.keyboard.R;
import nabu.iris.keyboard.latin.common.Constants;
import nabu.iris.keyboard.latin.utils.InputTypeUtils;

/**
 * Samsung-style + Smart Context English suggestion bar & Autocorrect.
 * - ZERO word splitting (movies, girls, happened, loading stay intact).
 * - Smart shortcut expansion (e.g. "y" -> "you" when followed by doing/are/mean).
 * - Personal typing cache learning (adapts to your style).
 * - Quick toggle button (⚙/OFF) on the bar.
 */
public final class WordSuggestionHelper {

    private static final int MAX_SUGGESTIONS = 3;
    private static final int MAX_PREFIX_LENGTH = 48;
    private static final int DEBOUNCE_MS = 50;
    private static final int CORE_SIZE = 2206;

    private static String[] sWords = new String[0];
    private static Map<String, Integer> sIndex = new HashMap<>();
    private static Map<String, List<Integer>> sPrefixBuckets = new HashMap<>();
    private static boolean sLoaded = false;
    private static final Object sLock = new Object();

    // Smart context shortcuts (e.g. "y" -> "you" before doing/are/mean)
    private static final Map<String, String> SHORTCUTS = new HashMap<>();
    private static final Set<String> SHORTCUT_TRIGGERS = new HashSet<>();
    static {
        SHORTCUTS.put("y", "you");
        SHORTCUTS.put("u", "you");
        SHORTCUTS.put("r", "are");
        SHORTCUTS.put("ur", "your");
        SHORTCUTS.put("im", "I'm");
        SHORTCUTS.put("ive", "I've");
        SHORTCUTS.put("dont", "don't");
        SHORTCUTS.put("cant", "can't");

        String[] nexts = {"doing", "are", "mean", "want", "know", "think", "got", "can", "will", "should", "would", "have", "had", "say", "said", "good", "well"};
        for (String n : nexts) SHORTCUT_TRIGGERS.add(n);
    }

    private static final Map<String, String> MANUAL_FIXES = new HashMap<>();
    static {
        String[][] fixes = {
            {"ive", "I've"}, {"im", "I'm"}, {"ill", "I'll"}, {"id", "I'd"},
            {"dont", "don't"}, {"cant", "can't"}, {"wont", "won't"},
            {"didnt", "didn't"}, {"doesnt", "doesn't"}, {"isnt", "isn't"},
            {"arent", "aren't"}, {"wasnt", "wasn't"}, {"werent", "weren't"},
            {"hasnt", "hasn't"}, {"havent", "haven't"}, {"hadnt", "hadn't"},
            {"shouldnt", "shouldn't"}, {"couldnt", "couldn't"},
            {"wouldnt", "wouldn't"}, {"aint", "ain't"},
            {"youre", "you're"}, {"youve", "you've"}, {"youll", "you'll"},
            {"youd", "you'd"}, {"hes", "he's"}, {"shes", "she's"},
            {"thats", "that's"}, {"whats", "what's"}, {"heres", "here's"},
            {"theres", "there's"}, {"lets", "let's"}, {"its", "it's"},
        };
        for (String[] f : fixes) MANUAL_FIXES.put(f[0], f[1]);
    }

    private final ClipboardBarController mController;
    private final Context mContext;
    private final View mSuggestionBar;
    private final TextView[] mChips = new TextView[MAX_SUGGESTIONS];
    private final View[] mDividers = new View[3];
    private final TextView mToggleBtn;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private Runnable mPendingUpdate;
    private String mLastPrefix = null;
    private boolean mEnabled = false;
    private boolean mUserDisabled = false;

    private final Map<String, Integer> mLearned = new HashMap<>();
    private final Set<String> mUserWords = new HashSet<>();

    public WordSuggestionHelper(ClipboardBarController controller, View inputView) {
        mController = controller;
        mContext = controller.getContext();
        mSuggestionBar = inputView.findViewById(R.id.word_suggestion_bar);
        mChips[0] = inputView.findViewById(R.id.suggestion_chip_0);
        mChips[1] = inputView.findViewById(R.id.suggestion_chip_1);
        mChips[2] = inputView.findViewById(R.id.suggestion_chip_2);
        mDividers[0] = inputView.findViewById(R.id.suggestion_divider_0);
        mDividers[1] = inputView.findViewById(R.id.suggestion_divider_1);
        mDividers[2] = inputView.findViewById(R.id.suggestion_divider_2);
        mToggleBtn = inputView.findViewById(R.id.suggestion_toggle_btn);

        if (mToggleBtn != null) {
            mToggleBtn.setOnClickListener(v -> toggleUserDisabled());
        }
        ensureWordListLoaded();
    }

    private void toggleUserDisabled() {
        mUserDisabled = !mUserDisabled;
        if (mToggleBtn != null) {
            mToggleBtn.setText(mUserDisabled ? "OFF" : "⚙");
        }
        if (mUserDisabled) {
            clearChips();
            // Keep bar visible ONLY showing the OFF button so user can toggle back on
            if (mSuggestionBar != null) mSuggestionBar.setVisibility(View.VISIBLE);
        } else {
            showForField();
        }
    }

    public void updateSuggestions() {
        if (mUserDisabled) return;
        if (mPendingUpdate != null) mHandler.removeCallbacks(mPendingUpdate);
        mPendingUpdate = this::doUpdate;
        mHandler.postDelayed(mPendingUpdate, DEBOUNCE_MS);
    }

    public void showForField() {
        if (mSuggestionBar == null) return;
        if (mUserDisabled) {
            mSuggestionBar.setVisibility(View.VISIBLE);
            if (mToggleBtn != null) mToggleBtn.setText("OFF");
            clearChips();
            return;
        }
        if (!isValidField()) {
            hideBar();
            return;
        }
        mEnabled = true;
        mLastPrefix = null;
        mSuggestionBar.setVisibility(View.VISIBLE);
        updateSuggestions();
    }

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
        if (mToggleBtn != null) {
            mToggleBtn.setTextColor(textColor);
            mToggleBtn.setBackground(makePressedBackground(isDark));
        }
        for (View div : mDividers) {
            if (div != null) div.setBackgroundColor(dividerColor);
        }
    }

    private void doUpdate() {
        mPendingUpdate = null;
        if (!mEnabled || mSuggestionBar == null || mUserDisabled) return;
        String typed = getCurrentWordRaw();
        String prefix = typed.toLowerCase(Locale.ENGLISH);
        if (prefix.equals(mLastPrefix)) return;
        mLastPrefix = prefix;
        if (prefix.length() < 1) {
            clearChips();
            return;
        }
        List<Candidate> suggestions = buildSuggestions(typed);
        if (suggestions.isEmpty()) {
            clearChips();
            return;
        }
        String center = displayForm(suggestions.get(0).word, typed);
        String left = suggestions.size() > 1
                ? displayForm(suggestions.get(1).word, typed) : null;
        String right = suggestions.size() > 2
                ? displayForm(suggestions.get(2).word, typed) : null;
        bindChip(mChips[0], left);
        bindChip(mChips[1], center);
        bindChip(mChips[2], right);
    }

    private void clearChips() {
        for (TextView chip : mChips) {
            if (chip == null) continue;
            chip.setText("");
            chip.setOnClickListener(null);
            chip.setClickable(false);
        }
    }

    private void bindChip(TextView chip, final String word) {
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

    private void ensureWordListLoaded() {
        if (sLoaded) return;
        synchronized (sLock) {
            if (sLoaded) return;
            List<String> tmp = new ArrayList<>(80000);
            Set<String> seen = new HashSet<>();
            try {
                InputStream is = mContext.getAssets().open("english_words.txt");
                BufferedReader reader = new BufferedReader(new InputStreamReader(is, "UTF-8"));
                String line;
                while ((line = reader.readLine()) != null) {
                    String w = line.trim().toLowerCase(Locale.ENGLISH);
                    if (!w.isEmpty() && seen.add(w)) tmp.add(w);
                }
                reader.close();
            } catch (IOException ignored) {}
            Map<String, Integer> index = new HashMap<>(tmp.size() * 2);
            Map<String, List<Integer>> buckets = new HashMap<>();
            for (int i = 0; i < tmp.size(); i++) {
                String w = tmp.get(i);
                index.put(w, i);
                int keyLen = Math.min(2, w.length());
                String key = w.substring(0, keyLen);
                List<Integer> bucket = buckets.get(key);
                if (bucket == null) {
                    bucket = new ArrayList<>();
                    buckets.put(key, bucket);
                }
                bucket.add(i);
            }
            sWords = tmp.toArray(new String[0]);
            sIndex = index;
            sPrefixBuckets = buckets;
            sLoaded = true;
        }
    }

    private static final class Candidate {
        final String word;
        final double score;
        Candidate(String word, double score) { this.word = word; this.score = score; }
    }

    private List<Candidate> buildSuggestions(String typedRaw) {
        String norm = normalize(typedRaw);
        List<Candidate> out = new ArrayList<>();
        if (norm.length() < 1 || !sLoaded) return out;
        Map<String, Double> scores = new HashMap<>();

        // Manual fixes
        String manual = MANUAL_FIXES.get(norm);
        if (manual != null) scores.put(manual.toLowerCase(Locale.ENGLISH), 100.0);

        // Shortcut check
        String sc = SHORTCUTS.get(norm);
        if (sc != null) scores.put(sc.toLowerCase(Locale.ENGLISH), 95.0);

        // Prefix match
        if (norm.length() >= 1) {
            String key = norm.substring(0, Math.min(2, norm.length()));
            List<Integer> bucket = sPrefixBuckets.get(key);
            if (bucket != null) {
                for (int idx : bucket) {
                    String w = sWords[idx];
                    if (normalize(w).startsWith(norm) && !w.equals(norm)) {
                        double s = 80.0 - Math.log10(idx + 1.0) * 3.0;
                        if (idx < CORE_SIZE) s += 10.0;
                        scores.put(w, Math.max(s, scores.getOrDefault(w, 0.0)));
                    }
                }
            }
        }

        // Strict typo match (distance 1 for words >= 4 chars)
        if (norm.length() >= 4) {
            String key = norm.substring(0, 2);
            List<Integer> bucket = sPrefixBuckets.get(key);
            if (bucket != null) {
                for (int idx : bucket) {
                    if (idx >= CORE_SIZE) continue;
                    String w = sWords[idx];
                    String wn = normalize(w);
                    if (Math.abs(wn.length() - norm.length()) > 1) continue;
                    if (editDistance(norm, wn, 1) <= 1) {
                        double s = 50.0 - Math.log10(idx + 1.0) * 2.0;
                        scores.put(w, Math.max(s, scores.getOrDefault(w, 0.0)));
                    }
                }
            }
        }

        for (String uw : mUserWords) {
            if (normalize(uw).startsWith(norm)) scores.put(uw, 90.0);
        }

        List<Candidate> list = new ArrayList<>();
        for (Map.Entry<String, Double> e : scores.entrySet()) {
            double s = e.getValue();
            Integer learned = mLearned.get(e.getKey());
            if (learned != null) s += Math.min(15.0, learned * 2.0);
            list.add(new Candidate(e.getKey(), s));
        }
        list.sort((a, b) -> Double.compare(b.score, a.score));
        if (list.size() > MAX_SUGGESTIONS) {
            return new ArrayList<>(list.subList(0, MAX_SUGGESTIONS));
        }
        return list;
    }

    private static String normalize(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == 39) continue;
            out.append(Character.toLowerCase(c));
        }
        return out.toString();
    }

    private boolean isDictWord(String w) {
        return sIndex.containsKey(w) || mUserWords.contains(w);
    }

    private static int editDistance(String a, String b, int maxDist) {
        int la = a.length(), lb = b.length();
        if (Math.abs(la - lb) > maxDist) return maxDist + 1;
        int[] prev = new int[lb + 1];
        int[] curr = new int[lb + 1];
        for (int j = 0; j <= lb; j++) prev[j] = j;
        for (int i = 1; i <= la; i++) {
            curr[0] = i;
            boolean rowMinBig = true;
            for (int j = 1; j <= lb; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
                if (curr[j] <= maxDist) rowMinBig = false;
            }
            if (rowMinBig) return maxDist + 1;
            int[] tmp = prev; prev = curr; curr = tmp;
        }
        return prev[lb];
    }

    public boolean maybeAutocorrect() {
        if (!mEnabled || !sLoaded || mUserDisabled) return false;
        String typedRaw = getCurrentWordRaw();
        if (typedRaw.length() < 1) return false;
        String norm = normalize(typedRaw);

        // Smart context shortcut expansion (e.g. "y" -> "you" if next word makes sense)
        String expansion = SHORTCUTS.get(norm);
        if (expansion != null) {
            // Check if next word or user intent triggers it
            String nextW = getNextOrPreviousWordContext();
            if (nextW != null && SHORTCUT_TRIGGERS.contains(nextW)) {
                applyReplacement(typedRaw, expansion);
                return true;
            }
        }

        if (isDictWord(typedRaw.toLowerCase(Locale.ENGLISH)) && !MANUAL_FIXES.containsKey(norm)) {
            return false;
        }
        List<Candidate> cands = buildSuggestions(typedRaw);
        if (cands.isEmpty()) return false;
        Candidate best = cands.get(0);
        double second = cands.size() > 1 ? cands.get(1).score : 0.0;
        if (best.score < 80.0 || (best.score - second < 25.0 && !MANUAL_FIXES.containsKey(norm))) {
            return false;
        }
        String replacement = displayForm(best.word, typedRaw);
        if (replacement.equalsIgnoreCase(typedRaw)) return false;
        applyReplacement(typedRaw, replacement);
        return true;
    }

    private void applyReplacement(String typedRaw, String replacement) {
        InputConnection conn = currentConnection();
        if (conn == null) return;
        conn.beginBatchEdit();
        conn.deleteSurroundingText(typedRaw.length(), 0);
        conn.commitText(replacement, 1);
        conn.endBatchEdit();
        mLastPrefix = null;
        // Learn user preference
        String lowered = replacement.toLowerCase(Locale.ENGLISH);
        mUserWords.add(lowered);
        Integer cur = mLearned.get(lowered);
        mLearned.put(lowered, cur == null ? 1 : cur + 1);
    }

    public void noteCommittedWord() {
        String typed = getCurrentWordRaw();
        if (typed != null && typed.length() >= 2) {
            mUserWords.add(typed.toLowerCase(Locale.ENGLISH));
        }
    }

    private String getNextOrPreviousWordContext() {
        InputConnection conn = currentConnection();
        if (conn == null) return null;
        CharSequence before = conn.getTextBeforeCursor(20, 0);
        if (before == null || before.length() == 0) return null;
        String text = before.toString();
        // Extract last completed word before current partial word
        int i = text.length() - 1;
        while (i >= 0 && (Character.isLetter(text.charAt(i)) || text.charAt(i) == 39)) i--;
        while (i >= 0 && !Character.isLetter(text.charAt(i))) i--;
        int end = i + 1;
        while (i >= 0 && (Character.isLetter(text.charAt(i)) || text.charAt(i) == 39)) i--;
        int start = i + 1;
        if (end <= start) return null;
        return text.substring(start, end).toLowerCase(Locale.ENGLISH);
    }

    private String displayForm(String dictWord, String typedRaw) {
        if (dictWord == null || dictWord.isEmpty()) return dictWord;
        if (typedRaw != null && !typedRaw.isEmpty()
                && Character.isUpperCase(typedRaw.charAt(0))) {
            return Character.toUpperCase(dictWord.charAt(0)) + dictWord.substring(1);
        }
        return dictWord;
    }

    private InputConnection currentConnection() {
        if (!(mContext instanceof LatinIME)) return null;
        return ((LatinIME) mContext).getCurrentInputConnection();
    }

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

    private String getCurrentWordRaw() {
        InputConnection conn = currentConnection();
        if (conn == null) return "";
        CharSequence before = conn.getTextBeforeCursor(MAX_PREFIX_LENGTH, 0);
        if (before == null || before.length() == 0) return "";
        int end = before.length();
        int start = end;
        while (start > 0) {
            char c = before.charAt(start - 1);
            if (Character.isLetter(c) || c == 39) start--;
            else break;
        }
        return before.subSequence(start, end).toString();
    }

    private void commitSuggestion(String word) {
        InputConnection conn = currentConnection();
        if (conn == null) return;
        String typed = getCurrentWordRaw();
        String lowered = word.toLowerCase(Locale.ENGLISH);
        Integer cur = mLearned.get(lowered);
        mLearned.put(lowered, cur == null ? 1 : cur + 1);
        mUserWords.add(lowered);
        conn.beginBatchEdit();
        conn.deleteSurroundingText(typed.length(), 0);
        conn.commitText(word + " ", 1);
        conn.endBatchEdit();
        mLastPrefix = "";
        clearChips();
    }

    private android.graphics.drawable.Drawable makePressedBackground(boolean isDark) {
        android.graphics.drawable.StateListDrawable sl = new android.graphics.drawable.StateListDrawable();
        sl.addState(new int[]{android.R.attr.state_pressed},
                new android.graphics.drawable.ColorDrawable(isDark ? 0x28FFFFFF : 0x18000000));
        sl.addState(new int[]{},
                new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        return sl;
    }
}
