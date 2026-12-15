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
import java.util.Collections;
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
 * Samsung-style English suggestion bar + on-Space autocorrect.
 *
 * Suggestions while typing: prefix matches over english_words.txt
 * (frequency core first, then hunspell en_US), boosted by
 *  - case: typed "Ive" matches "I've" forms first,
 *  - context: previous completed word (bigram collocations),
 *  - learned counts for words the user picks / commits.
 *
 * Autocorrect on Space/Enter/punctuation (see maybeAutocorrect): only
 * fires when the typed word is NOT a dictionary word (or is a known
 * misspelling key in MANUAL_FIXES) and the best candidate is
 * unambiguous (big score gap + small edit distance, or exact
 * apostrophe-less contraction). Known words are never rewritten.
 * Word splitting ("longnshot" -> "long shot") is handled by the same
 * path. Capitalization of the typed word is preserved.
 *
 * The bar itself never hides between words (blanked chips instead).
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

    /** Previous-word -> likely next words (lightweight Samsung-like context). */
    private static final Map<String, String[]> BIGRAMS = new HashMap<>();
    static {
        String[][] bg = {
            {"i", "'m", "'ll", "'ve", "'d"},
            {"you", "'re", "'ve", "'ll", "'d"},
            {"he", "'s", "'ll", "'d"},
            {"she", "'s", "'ll", "'d"},
            {"it", "'s", "'ll", "'d"},
            {"we", "'re", "'ve", "'ll", "'d"},
            {"they", "'re", "'ve", "'ll", "'d"},
            {"that", "'s", "'ll", "'d"},
            {"what", "'s"}, {"here", "'s"}, {"there", "'s"},
            {"the", "best", "same", "first", "only", "most", "other", "new"},
            {"a", "lot", "little", "few", "bit", "long", "great", "good"},
            {"thank", "you"}, {"how", "are", "is", "do", "about"},
            {"good", "morning", "night", "luck"},
            {"see", "you"}, {"of", "course"}, {"as", "well"},
            {"long", "shot", "time", "ago"},
            {"take", "care"}, {"be", "careful"},
        };
        for (String[] row : bg) {
            String[] rest = new String[row.length - 1];
            System.arraycopy(row, 1, rest, 0, rest.length);
            BIGRAMS.put(row[0], rest);
        }
    }

    private static final double SCORE_PREFIX = 100.0;
    private static final double SCORE_MANUAL = 90.0;
    private static final double SCORE_GAP = 25.0;
    private static final double MIN_CONFIDENCE = 60.0;

    private final ClipboardBarController mController;
    private final Context mContext;
    private final View mSuggestionBar;
    private final TextView[] mChips = new TextView[MAX_SUGGESTIONS];
    private final View[] mDividers = new View[MAX_SUGGESTIONS - 1];
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private Runnable mPendingUpdate;
    private String mLastPrefix = null;
    private boolean mEnabled = false;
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
        ensureWordListLoaded();
    }

    public void updateSuggestions() {
        if (mPendingUpdate != null) mHandler.removeCallbacks(mPendingUpdate);
        mPendingUpdate = this::doUpdate;
        mHandler.postDelayed(mPendingUpdate, DEBOUNCE_MS);
    }

    public void showForField() {
        if (mSuggestionBar == null) return;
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
        for (View div : mDividers) {
            if (div != null) div.setBackgroundColor(dividerColor);
        }
    }

    private void doUpdate() {
        mPendingUpdate = null;
        if (!mEnabled || mSuggestionBar == null) return;
        String typed = getCurrentWordRaw();
        String prefix = typed.toLowerCase(Locale.ENGLISH);
        if (prefix.equals(mLastPrefix)) return;
        mLastPrefix = prefix;
        if (prefix.length() < 2) {
            clearChips();
            return;
        }
        List<Candidate> suggestions = buildSuggestions(typed, getPreviousWord());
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

    // -------------------------------------------------------------------------
    // Candidates

    private static final class Candidate {
        final String word;
        final double score;
        Candidate(String word, double score) { this.word = word; this.score = score; }
    }

    private List<Candidate> buildSuggestions(String typedRaw, String prevWord) {
        String norm = normalize(typedRaw);
        List<Candidate> out = new ArrayList<>();
        if (norm.length() < 2 || !sLoaded) return out;
        Map<String, Double> scores = new HashMap<>();

        // Manual contraction/misspelling fixes beat everything.
        String manual = MANUAL_FIXES.get(norm);
        if (manual != null) scores.put(manual.toLowerCase(Locale.ENGLISH), SCORE_MANUAL);

        // Prefix bucket (first 2 chars) on normalized forms.
        if (norm.length() >= 2) {
            String key = norm.substring(0, 2);
            List<Integer> bucket = sPrefixBuckets.get(key);
            if (bucket != null) {
                for (int idx : bucket) {
                    String w = sWords[idx];
                    if (normalize(w).startsWith(norm) && !w.equals(norm)) {
                        double s = SCORE_PREFIX - Math.log10(idx + 1.0) * 4.0;
                        if (idx < CORE_SIZE) s += 8.0;
                        scores.put(w, Math.max(s, scores.getOrDefault(w, 0.0)));
                    }
                }
            }
        }

        // Fuzzy matches for typos (short words only with distance 1).
        int maxDist = norm.length() <= 4 ? 1 : (norm.length() <= 7 ? 2 : 3);
        if (norm.length() >= 3) {
            String key = norm.substring(0, 2);
            List<Integer> bucket = sPrefixBuckets.get(key);
            if (bucket != null) {
                for (int idx : bucket) {
                    String w = sWords[idx];
                    String wn = normalize(w);
                    if (Math.abs(wn.length() - norm.length()) > maxDist) continue;
                    int d = editDistance(norm, wn, maxDist);
                    if (d <= maxDist) {
                        double s = 70.0 - d * 12.0 - Math.log10(idx + 1.0) * 3.0;
                        scores.put(w, Math.max(s, scores.getOrDefault(w, 0.0)));
                    }
                }
            }
        }

        // Word splitting: typed "longnshot" -> "long shot".
        String split = bestSplit(norm);
        if (split != null) scores.put(split, 75.0);

        // User words always offered.
        for (String uw : mUserWords) {
            if (normalize(uw).startsWith(norm)) scores.put(uw, 95.0);
        }

        List<Candidate> list = new ArrayList<>();
        for (Map.Entry<String, Double> e : scores.entrySet()) {
            double s = e.getValue();
            Integer learned = mLearned.get(e.getKey());
            if (learned != null) s += Math.min(20.0, learned * 2.0);
            s += bigramBoost(prevWord, e.getKey());
            s += caseBoost(typedRaw, e.getKey());
            list.add(new Candidate(e.getKey(), s));
        }
        list.sort((a, b) -> Double.compare(b.score, a.score));
        if (list.size() > MAX_SUGGESTIONS) {
            return new ArrayList<>(list.subList(0, MAX_SUGGESTIONS));
        }
        return list;
    }

    private double bigramBoost(String prevWord, String word) {
        if (prevWord == null || prevWord.isEmpty()) return 0.0;
        String[] nexts = BIGRAMS.get(prevWord);
        if (nexts == null) return 0.0;
        for (String nx : nexts) {
            if (word.startsWith(nx)) return 15.0;
        }
        return 0.0;
    }

    private double caseBoost(String typedRaw, String word) {
        if (typedRaw == null || typedRaw.isEmpty()) return 0.0;
        if (Character.isUpperCase(typedRaw.charAt(0)) && !word.isEmpty()) {
            char wc = word.charAt(0);
            if (wc == 'i' && word.length() > 1 && word.charAt(1) == '\'') return 10.0;
        }
        return 0.0;
    }

    private static String normalize(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\'') continue;
            out.append(Character.toLowerCase(c));
        }
        return out.toString();
    }

    private static final Set<String> SPLIT_PHRASES = new HashSet<>();
    static {
        String[] phrases = {"long shot", "good morning", "good night",
            "thank you", "how are", "see you", "of course", "take care",
            "be careful", "as well", "happy birthday", "good luck",
            "well done", "never mind", "a lot", "at least", "in fact",
            "best friend", "high school", "last night", "this morning"};
        Collections.addAll(SPLIT_PHRASES, phrases);
    }

    private String bestSplit(String norm) {
        if (norm.length() < 5) return null;
        String exact = exactSplit(norm);
        if (exact != null) return exact;
        // Delete-one-char then exact split (covers stray letter at boundary,
        // e.g. "longnshot" -> delete 'n' -> "long shot").
        for (int d = 0; d < norm.length(); d++) {
            String reduced = norm.substring(0, d) + norm.substring(d + 1);
            if (reduced.length() < 4) continue;
            String cand = exactSplit(reduced);
            if (cand != null) return cand;
        }
        // Fuzzy halves fallback.
        String best = null;
        int bestScore = Integer.MAX_VALUE;
        for (int i = 2; i <= norm.length() - 2; i++) {
            String a = norm.substring(0, i);
            String b = norm.substring(i);
            CandidateFix fa = bestFix(a);
            CandidateFix fb = bestFix(b);
            if (fa == null || fb == null) continue;
            int score = Math.min(fa.rank, 8000) + Math.min(fb.rank, 8000)
                    + (fa.distance + fb.distance) * 4000;
            if (SPLIT_PHRASES.contains(fa.word + " " + fb.word)) score -= 100000;
            if (score < bestScore) {
                bestScore = score;
                best = fa.word + " " + fb.word;
            }
        }
        return best;
    }

    private String exactSplit(String norm) {
        String best = null;
        int bestScore = Integer.MAX_VALUE;
        for (int i = 2; i <= norm.length() - 2; i++) {
            String a = norm.substring(0, i);
            String b = norm.substring(i);
            if (!isDictWord(a) || !isDictWord(b)) continue;
            int score = Math.min(rankOf(a), 8000) + Math.min(rankOf(b), 8000)
                    + Math.abs(a.length() - b.length()) * 50;
            if (SPLIT_PHRASES.contains(a + " " + b)) score -= 100000;
            if (score < bestScore) {
                bestScore = score;
                best = a + " " + b;
            }
        }
        return best;
    }

    private static final class CandidateFix {
        final String word;
        final int rank;
        final int distance;
        CandidateFix(String word, int rank, int distance) {
            this.word = word; this.rank = rank; this.distance = distance;
        }
    }

    /** Exact dict word, else closest dict word within distance 1 (same 2-char bucket). */
    private CandidateFix bestFix(String frag) {
        if (frag.length() < 2) return null;
        Integer exact = sIndex.get(frag);
        if (exact != null) return new CandidateFix(frag, exact, 0);
        if (mUserWords.contains(frag)) return new CandidateFix(frag, 0, 0);
        List<Integer> bucket = sPrefixBuckets.get(frag.substring(0, Math.min(2, frag.length())));
        if (bucket == null) return null;
        String bestWord = null;
        int bestRank = Integer.MAX_VALUE;
        for (int idx : bucket) {
            String w = sWords[idx];
            if (Math.abs(w.length() - frag.length()) > 1) continue;
            if (editDistance(frag, w, 1) <= 1) {
                if (idx < bestRank) { bestRank = idx; bestWord = w; }
            }
        }
        return bestWord == null ? null : new CandidateFix(bestWord, bestRank, 1);
    }

    private boolean isDictWord(String w) {
        return sIndex.containsKey(w) || mUserWords.contains(w);
    }

    private int rankOf(String w) {
        Integer r = sIndex.get(w);
        return r == null ? Integer.MAX_VALUE / 2 : r;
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

    // -------------------------------------------------------------------------
    // Autocorrect on Space / Enter / punctuation

    /**
     * Called from LatinIME before a space/enter/punctuation commits.
     * Returns true if it corrected the word (caller should then NOT
     * commit the separator... actually caller still commits it after
     * replacement via the normal path; we only swap the word text).
     * Only fires for non-dictionary words with an unambiguous best fix.
     */
    public boolean maybeAutocorrect() {
        if (!mEnabled || !sLoaded) return false;
        String typedRaw = getCurrentWordRaw();
        if (typedRaw.length() < 2) return false;
        String norm = normalize(typedRaw);
        if (norm.length() < 2) return false;
        if (isDictWord(typedRaw.toLowerCase(Locale.ENGLISH))) {
            return false; // real word: never auto-rewrite (manual forms
            // for ill/its/id/cant still surface as suggestion chips)
        }
        List<Candidate> cands = buildSuggestions(typedRaw, getPreviousWord());
        if (cands.isEmpty()) {
            learnUserWord(typedRaw);
            return false;
        }
        Candidate best = cands.get(0);
        double second = cands.size() > 1 ? cands.get(1).score : 0.0;
        boolean confident = best.score >= MIN_CONFIDENCE
                && (best.score - second >= SCORE_GAP || isManualOrSplit(best, norm));
        if (!confident) {
            learnUserWord(typedRaw);
            return false;
        }
        String replacement = displayForm(best.word, typedRaw);
        if (replacement.equalsIgnoreCase(typedRaw)) return false;
        InputConnection conn = currentConnection();
        if (conn == null) return false;
        conn.beginBatchEdit();
        conn.deleteSurroundingText(typedRaw.length(), 0);
        conn.commitText(replacement, 1);
        conn.endBatchEdit();
        mLastPrefix = null;
        return true;
    }

    private boolean isManualOrSplit(Candidate c, String norm) {
        String manual = MANUAL_FIXES.get(norm);
        if (manual != null && (c.word.equalsIgnoreCase(manual)
                || normalize(c.word).equals(normalize(manual)))) return true;
        return c.word.contains(" ");
    }

    private void learnUserWord(String typedRaw) {
        String w = typedRaw.toLowerCase(Locale.ENGLISH);
        if (w.length() >= 2) mUserWords.add(w);
    }

    /** Called by LatinIME on Space with an empty word: learn prev word pairing. */
    public void noteCommittedWord() {
        // Lightweight: remember the just-committed word as a user word so
        // it starts being suggested. (Full bigram learning needs cursor
        // tracking; kept simple and safe.)
        String prev = getPreviousWord();
        if (prev != null && prev.length() >= 2) mUserWords.add(prev);
    }

    // -------------------------------------------------------------------------
    // Form / IO helpers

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
            if (Character.isLetter(c) || c == '\'') start--;
            else break;
        }
        return before.subSequence(start, end).toString();
    }

    private String getPreviousWord() {
        InputConnection conn = currentConnection();
        if (conn == null) return null;
        CharSequence before = conn.getTextBeforeCursor(MAX_PREFIX_LENGTH, 0);
        if (before == null || before.length() == 0) return null;
        String text = before.toString();
        int end = text.length();
        // Skip back over the current (partial) word.
        while (end > 0 && (Character.isLetter(text.charAt(end - 1))
                || text.charAt(end - 1) == '\'')) end--;
        // Skip separators between previous word and current word.
        while (end > 0 && !Character.isLetter(text.charAt(end - 1))
                && text.charAt(end - 1) != '\'') end--;
        int wEnd = end;
        int wStart = wEnd;
        while (wStart > 0 && (Character.isLetter(text.charAt(wStart - 1))
                || text.charAt(wStart - 1) == '\'')) wStart--;
        if (wEnd <= wStart) return null;
        return text.substring(wStart, wEnd).toLowerCase(Locale.ENGLISH);
    }

    private void commitSuggestion(String word) {
        InputConnection conn = currentConnection();
        if (conn == null) return;
        String typed = getCurrentWordRaw();
        String lowered = word.toLowerCase(Locale.ENGLISH);
        Integer cur = mLearned.get(lowered);
        mLearned.put(lowered, cur == null ? 1 : cur + 1);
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
