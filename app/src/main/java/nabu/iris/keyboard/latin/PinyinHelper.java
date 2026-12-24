/*
 * Copyright (C) 2026 Latin IME Customizer
 *
 * Pinyin composing helper for the zh_CN "pinyin" subtype.
 *
 * Letters are buffered (up to MAX_PINYIN_LENGTH) and segmented with a
 * DP/K-best search over the dictionary in assets/pinyin_dict.txt, so a
 * whole sentence can be composed at once (e.g. "nihaoshijie" -> best
 * candidate). The center suggestion chip shows the best full-sentence
 * candidate, left/right the next ones (Samsung style). Tapping a chip
 * or pressing Space commits that candidate; if it only covers part of
 * the buffer, the remainder stays composing. Backspace edits the
 * buffer. Any other key flushes the best full-cover candidate (or the
 * raw pinyin) and is then handled normally.
 *
 * Scoring (tuned offline against test sentences): per segment,
 *   10*hanziLen - PENALTY + multiCharBonus - rankPenalty
 *   + seedBonus (only first SEED_RANK dict lines are frequency-ordered;
 *     the rest of the file is codepoint-ordered)
 *   + popularity (dict entries containing the char) for single chars
 *   + curated BOOST for very common characters
 * plus a bigram bonus when adjacent segments form a known collocation
 * (hand list + bigrams extracted from seed phrases), and a small
 * learned boost for candidates the user picks explicitly.
 * 'v'/'ü' input is canonicalized to 'u' (dict "lv" entries are also
 * registered under "lu").
 */

package nabu.iris.keyboard.latin;

import android.content.Context;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import nabu.iris.keyboard.R;
import nabu.iris.keyboard.latin.common.Constants;
import nabu.iris.keyboard.latin.utils.InputTypeUtils;
import nabu.iris.keyboard.latin.utils.SubtypeLocaleUtils;

public final class PinyinHelper {

    private static final int MAX_PINYIN_LENGTH = 80;
    private static final int MAX_CANDIDATES = 3;
    private static final int MAX_DICT_ENTRIES = 60000;
    private static final int MAX_SEGMENT_PINYIN = 12;
    private static final int MAX_TAIL_PINYIN = 6;
    private static final int KEEP_PER_STATE = 10;
    private static final int SEED_RANK = 314;
    private static final double SEGMENT_PENALTY = 14.0;
    private static final double MULTI_CHAR_BONUS = 2.0;
    private static final double RANK_COEF = 0.035;
    private static final double POP_COEF = 0.9;
    private static final double BIGRAM_BONUS = 4.0;
    private static final double LEARNED_STEP = 3.0;
    private static final double LEARNED_MAX = 9.0;

    private static final Map<Character, Double> BOOST = new HashMap<>();
    static {
        String[] pairs = {
            "没:6", "都:6", "的:6", "了:6", "你:6", "是:5", "不:5", "在:5",
            "有:5", "我:5", "他:5", "去:5", "好:5", "和:4", "人:4", "大:4",
            "上:4", "国:4", "她:4", "它:4", "们:4", "这:4", "那:4", "个:4",
            "来:4", "就:4", "也:4", "很:4", "还:4", "会:4", "能:4", "要:4",
            "想:4", "说:4", "看:4", "吃:4", "做:4", "到:4", "下:4", "中:4",
            "学:4", "天:4", "今:4", "听:3", "喝:3", "走:3", "买:3", "给:3",
            "让:3", "把:3", "被:3", "从:3", "里:3", "外:3", "前:3", "后:3",
            "左:3", "右:3", "生:3", "工:3", "作:3", "活:3", "时:3", "明:3",
            "昨:3", "早:3", "晚:3", "夜:3", "年:3", "月:3", "日:3", "点:3",
            "校:3", "习:2", "间:2", "午:2", "分:2"
        };
        for (String pair : pairs) {
            int c = pair.indexOf(':');
            BOOST.put(pair.charAt(0), Double.parseDouble(pair.substring(c + 1)));
        }
    }

    private static final String[] MANUAL_BIGRAMS = {
        "去了", "来了", "好了", "走了", "吃了", "喝了", "看了", "做了",
        "到了", "回家", "回来", "出去", "进来", "起来", "下来", "过去",
        "都好", "很好", "真好", "还好", "都有", "没有", "没事", "是吗",
        "好吗", "你好", "一起去", "去吃饭", "没吃", "油饭", "饭了", "都去",
        "都来", "都是", "没来", "没去", "没看", "没说", "好的", "行了", "成了"
    };

    private static final class Entry {
        final String hanzi;
        final int rank;
        double score;
        Entry(String hanzi, int rank) { this.hanzi = hanzi; this.rank = rank; }
    }

    private static final class Candidate {
        final double score;
        final String hanzi;
        final int firstLen;
        final int covered;
        Candidate(double score, String hanzi, int firstLen, int covered) {
            this.score = score; this.hanzi = hanzi;
            this.firstLen = firstLen; this.covered = covered;
        }
    }

    private static final Map<String, List<Entry>> sByPinyin = new HashMap<>();
    private static final Set<String> sSingleSyllables = new HashSet<>();
    private static final Set<String> sSyllablePrefixes = new HashSet<>();
    private static final Set<String> sBigrams = new HashSet<>();
    private static volatile boolean sLoaded = false;
    private static final Object sLock = new Object();

    private final ClipboardBarController mController;
    private final Context mContext;
    private final View mSuggestionBar;
    private final View mPinyinComposingBar;
    private final TextView mPinyinComposingText;
    private final TextView[] mChips = new TextView[MAX_CANDIDATES];
    private final View[] mDividers = new View[MAX_CANDIDATES - 1];
    private final StringBuilder mComposing = new StringBuilder();
    private final List<Candidate> mCandidates = new ArrayList<>();
    private final Map<String, Double> mLearned = new HashMap<>();
    private boolean mEnabled = false;

    public PinyinHelper(ClipboardBarController controller, View inputView) {
        mController = controller;
        mContext = controller.getContext();
        mSuggestionBar = inputView.findViewById(R.id.word_suggestion_bar);
        mPinyinComposingBar = inputView.findViewById(R.id.pinyin_composing_bar);
        mPinyinComposingText = inputView.findViewById(R.id.pinyin_composing_text);
        mChips[0] = inputView.findViewById(R.id.suggestion_chip_0);
        mChips[1] = inputView.findViewById(R.id.suggestion_chip_1);
        mChips[2] = inputView.findViewById(R.id.suggestion_chip_2);
        mDividers[0] = inputView.findViewById(R.id.suggestion_divider_0);
        mDividers[1] = inputView.findViewById(R.id.suggestion_divider_1);
        startDictLoad();
    }

    public boolean isPinyinSubtype() {
        Subtype subtype = RichInputMethodManager.getInstance().getCurrentSubtype();
        return subtype != null
                && SubtypeLocaleUtils.LAYOUT_PINYIN.equals(subtype.getKeyboardLayoutSet());
    }

    public boolean hasComposing() {
        return mComposing.length() > 0;
    }

    public String getComposing() {
        return mComposing.toString();
    }

    public void showForField() {
        if (mSuggestionBar == null) return;
        if (!isValidField()) {
            hideBar();
            return;
        }
        mEnabled = true;
        clearComposing();
        if (isPinyinSubtype()) {
            mSuggestionBar.setVisibility(View.VISIBLE);
            refreshChips();
        }
    }

    public void hide() {
        mEnabled = false;
        clearComposing();
        hideBar();
    }

    public void resetComposing() {
        clearComposing();
        if (isPinyinSubtype() && mSuggestionBar != null) {
            mSuggestionBar.setVisibility(View.VISIBLE);
            refreshChips();
        }
    }

    public boolean onCodeInput(int codePoint) {
        if (!mEnabled || !isPinyinSubtype()) return false;
        if ((codePoint >= 'a' && codePoint <= 'z')
                || (codePoint >= 'A' && codePoint <= 'Z')) {
            if (mComposing.length() < MAX_PINYIN_LENGTH) {
                mComposing.append(Character.toLowerCase((char) codePoint));
                refreshChips();
            }
            return true;
        }
        if (mComposing.length() == 0) return false;
        if (codePoint == Constants.CODE_DELETE) {
            mComposing.setLength(mComposing.length() - 1);
            refreshChips();
            return true;
        }
        if (codePoint == Constants.CODE_SPACE) {
            commitBest();
            return true;
        }
        flushBestOrRaw();
        return false;
    }

    public boolean onTextInput(String rawText) {
        if (!mEnabled || !isPinyinSubtype() || rawText == null || rawText.isEmpty()) {
            return false;
        }
        boolean allLetters = true;
        for (int i = 0; i < rawText.length(); i++) {
            if (!Character.isLetter(rawText.charAt(i))) {
                allLetters = false;
                break;
            }
        }
        if (allLetters) {
            for (int i = 0; i < rawText.length()
                    && mComposing.length() < MAX_PINYIN_LENGTH; i++) {
                mComposing.append(Character.toLowerCase(rawText.charAt(i)));
            }
            refreshChips();
            return true;
        }
        flushBestOrRaw();
        return false;
    }

    /** 'v' and 'ü' both mean 'u' in pinyin input; dict has both lv/lu forms. */
    private static String canonical(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            out.append(c == 'v' || c == 'ü' ? 'u' : c);
        }
        return out.toString();
    }

    private void startDictLoad() {
        if (sLoaded) return;
        Thread thread = new Thread(() -> {
            synchronized (sLock) {
                if (sLoaded) return;
                Map<String, List<Entry>> byPinyin = new HashMap<>();
                Map<Character, Integer> popularity = new HashMap<>();
                Set<String> seenEntry = new HashSet<>();
                Set<String> bigrams = new HashSet<>();
                for (String b : MANUAL_BIGRAMS) bigrams.add(b);
                List<String[]> seedPhrases = new ArrayList<>();
                int rank = 0;
                try {
                    InputStream is = mContext.getAssets().open("pinyin_dict.txt");
                    BufferedReader reader =
                            new BufferedReader(new InputStreamReader(is, "UTF-8"));
                    String line;
                    while ((line = reader.readLine()) != null
                            && rank < MAX_DICT_ENTRIES) {
                        int tab = line.indexOf('\t');
                        if (tab <= 0 || tab == line.length() - 1) continue;
                        String hanzi = line.substring(0, tab).trim();
                        String pinyin = line.substring(tab + 1).trim()
                                .toLowerCase(Locale.ENGLISH);
                        if (hanzi.isEmpty() || pinyin.isEmpty()) continue;
                        if (!seenEntry.add(hanzi + '\t' + pinyin)) {
                            rank++;
                            continue;
                        }
                        addEntry(byPinyin, pinyin, hanzi, rank);
                        if (pinyin.contains("v")) {
                            addEntry(byPinyin, pinyin.replace('v', 'u'), hanzi, rank);
                        }
                        for (int i = 0; i < hanzi.length(); i++) {
                            char ch = hanzi.charAt(i);
                            Integer prev = popularity.get(ch);
                            popularity.put(ch, prev == null ? 1 : prev + 1);
                        }
                        if (rank < SEED_RANK && hanzi.length() >= 3) {
                            seedPhrases.add(new String[]{hanzi, pinyin});
                        }
                        rank++;
                    }
                    reader.close();
                } catch (IOException ignored) {}
                for (String[] sp : seedPhrases) {
                    String hz = sp[0];
                    for (int i = 0; i + 1 < hz.length(); i++) {
                        bigrams.add(hz.substring(i, i + 2));
                    }
                }
                Set<String> syllables = new HashSet<>();
                Set<String> prefixes = new HashSet<>();
                synchronized (sByPinyin) {
                    sByPinyin.clear();
                    for (Map.Entry<String, List<Entry>> e : byPinyin.entrySet()) {
                        List<Entry> list = e.getValue();
                        for (Entry entry : list) {
                            entry.score = segmentScore(entry, popularity);
                        }
                        if (!list.isEmpty() && list.get(0).hanzi.length() == 1) {
                            List<Entry> sorted = new ArrayList<>(list);
                            Collections.sort(sorted, (a, b) ->
                                    Double.compare(b.score, a.score));
                            List<Entry> trimmed = sorted.size() > 8
                                    ? new ArrayList<>(sorted.subList(0, 8)) : sorted;
                            sByPinyin.put(e.getKey(), trimmed);
                        } else {
                            List<Entry> trimmed = list.size() > 4
                                    ? new ArrayList<>(list.subList(0, 4)) : list;
                            sByPinyin.put(e.getKey(), trimmed);
                        }
                        if (!list.isEmpty() && list.get(0).hanzi.length() == 1) {
                            syllables.add(e.getKey());
                        }
                    }
                    sSingleSyllables.clear();
                    sSingleSyllables.addAll(syllables);
                    sSyllablePrefixes.clear();
                    for (String syl : syllables) {
                        for (int i = 1; i < syl.length(); i++) {
                            prefixes.add(syl.substring(0, i));
                        }
                    }
                    sSyllablePrefixes.addAll(prefixes);
                    sBigrams.clear();
                    sBigrams.addAll(bigrams);
                }
                sLoaded = true;
            }
        }, "pinyin-dict-loader");
        thread.setDaemon(true);
        thread.start();
    }

    private static void addEntry(Map<String, List<Entry>> byPinyin,
            String pinyin, String hanzi, int rank) {
        List<Entry> list = byPinyin.get(pinyin);
        if (list == null) {
            list = new ArrayList<>();
            byPinyin.put(pinyin, list);
        }
        for (Entry e : list) {
            if (e.hanzi.equals(hanzi)) return;
        }
        list.add(new Entry(hanzi, rank));
    }

    private static double segmentScore(Entry entry,
            Map<Character, Integer> popularity) {
        String hanzi = entry.hanzi;
        int hl = hanzi.length();
        double s = 10.0 * hl - SEGMENT_PENALTY
                + (hl >= 2 ? MULTI_CHAR_BONUS : 0.0)
                - RANK_COEF * Math.sqrt(Math.min(entry.rank, 30000));
        if (entry.rank < SEED_RANK) {
            s += 1.6 - 0.9 * Math.log10(entry.rank + 1.0);
        }
        if (hl == 1) {
            char ch = hanzi.charAt(0);
            Integer pop = popularity.get(ch);
            if (pop != null) s += POP_COEF * Math.log10(pop + 1.0);
            Double boost = BOOST.get(ch);
            if (boost != null) s += boost;
        }
        return s;
    }

    private boolean isValidSyllablePrefix(String t) {
        synchronized (sByPinyin) {
            return sSingleSyllables.contains(t) || sSyllablePrefixes.contains(t);
        }
    }

    private void refreshChips() {
        // Synchronous: pressing Space immediately after typing must see the
        // candidates for the current buffer (old async version committed
        // stale candidates, e.g. only " ni ").
        doRefresh();
    }

    private void doRefresh() {
        if (!mEnabled || mSuggestionBar == null) return;
        if (!isPinyinSubtype()) return;
        mSuggestionBar.setVisibility(View.VISIBLE);
        
        if (mComposing.length() > 0) {
            if (mPinyinComposingBar != null) mPinyinComposingBar.setVisibility(View.VISIBLE);
            if (mPinyinComposingText != null) mPinyinComposingText.setText(mComposing.toString());
        } else {
            if (mPinyinComposingBar != null) mPinyinComposingBar.setVisibility(View.GONE);
        }

        mCandidates.clear();
        if (mComposing.length() > 0 && sLoaded) {
            mCandidates.addAll(buildCandidates(mComposing.toString()));
        }
        
        // All 3 chips dedicated to Hanzi sentence / word candidates (Samsung style)
        String left = !mCandidates.isEmpty() ? mCandidates.get(0).hanzi : "";
        String center = mCandidates.size() > 1 ? mCandidates.get(1).hanzi : "";
        String right = mCandidates.size() > 2 ? mCandidates.get(2).hanzi : "";

        bindChip(mChips[0], left, 0);
        bindChip(mChips[1], center, 1);
        bindChip(mChips[2], right, 2);
    }

    private void bindRawPinyinChip(TextView chip, String text) {
        if (chip == null) return;
        if (text == null || text.isEmpty()) {
            chip.setText("");
            chip.setOnClickListener(null);
            chip.setClickable(false);
        } else {
            chip.setText(text);
            chip.setClickable(true);
            // Tapping raw pinyin commits raw pinyin text
            chip.setOnClickListener(v -> commitRawPinyin());
        }
    }

    private void commitRawPinyin() {
        if (mComposing.length() == 0) return;
        InputConnection conn = currentConnection();
        if (conn != null) {
            conn.commitText(mComposing.toString(), 1);
        }
        clearComposing();
        refreshChips();
    }

    private void bindChip(TextView chip, String text, int candidateIndex) {
        if (chip == null) return;
        if (text == null || text.isEmpty()) {
            chip.setText("");
            chip.setOnClickListener(null);
            chip.setClickable(false);
        } else {
            chip.setText(text);
            chip.setClickable(true);
            chip.setOnClickListener(v -> onCandidateChosen(candidateIndex));
        }
    }

    private static final class Path {
        final double score;
        final String hanzi;
        final int firstLen;
        Path(double score, String hanzi, int firstLen) {
            this.score = score; this.hanzi = hanzi; this.firstLen = firstLen;
        }
    }

    private List<Candidate> buildCandidates(String rawBuffer) {
        String buf = canonical(rawBuffer);
        int n = buf.length();
        List<Candidate> merged = new ArrayList<>();
        if (n == 0) return merged;
        @SuppressWarnings("unchecked")
        List<Path>[] dp = new List[n + 1];
        dp[n] = new ArrayList<>();
        dp[n].add(new Path(0.0, "", 0));
        synchronized (sByPinyin) {
            for (int i = n - 1; i >= 0; i--) {
                List<Path> opts = new ArrayList<>();
                int maxLen = Math.min(MAX_SEGMENT_PINYIN, n - i);
                for (int len = 1; len <= maxLen; len++) {
                    String sub = buf.substring(i, i + len);
                    List<Entry> entries = sByPinyin.get(sub);
                    if (entries == null || dp[i + len] == null) continue;
                    for (Entry e : entries) {
                        double learned = learnedBoost(e.hanzi);
                        for (Path tail : dp[i + len]) {
                            double score = e.score + learned + tail.score;
                            if (!tail.hanzi.isEmpty()
                                    && e.hanzi.length() > 0
                                    && tail.hanzi.length() > 0
                                    && sBigrams.contains(
                                            e.hanzi.charAt(e.hanzi.length() - 1)
                                                    + tail.hanzi.substring(0, 1))) {
                                score += BIGRAM_BONUS;
                            }
                            opts.add(new Path(score, e.hanzi + tail.hanzi, len));
                        }
                    }
                }
                String suffix = buf.substring(i);
                if (suffix.length() <= MAX_TAIL_PINYIN
                        && isValidSyllablePrefixLocked(suffix)) {
                    opts.add(new Path(-2.0 - 1.5 * suffix.length(), "", 0));
                }
                dedupeAndTrim(opts);
                dp[i] = opts;
            }
            for (Path p : dp[0]) {
                merged.add(new Candidate(p.score, p.hanzi, p.firstLen, n));
            }
            for (int cut = n - 1; cut >= 1; cut--) {
                String sub = buf.substring(0, cut);
                String rem = buf.substring(cut);
                List<Entry> entries = sByPinyin.get(sub);
                if (entries != null && rem.length() <= MAX_TAIL_PINYIN
                        && isValidSyllablePrefixLocked(rem)) {
                    int limit = Math.min(2, entries.size());
                    for (int k = 0; k < limit; k++) {
                        Entry e = entries.get(k);
                        merged.add(new Candidate(
                                e.score + learnedBoost(e.hanzi) - 6.0 - rem.length(),
                                e.hanzi, cut, cut));
                    }
                    break;
                }
            }
        }
        merged.sort((a, b) -> Double.compare(b.score, a.score));
        List<Candidate> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Candidate c : merged) {
            if (c.hanzi.isEmpty() || !seen.add(c.hanzi)) continue;
            out.add(c);
            if (out.size() >= MAX_CANDIDATES) break;
        }
        return out;
    }

    private boolean isValidSyllablePrefixLocked(String t) {
        return sSingleSyllables.contains(t) || sSyllablePrefixes.contains(t);
    }

    private static void dedupeAndTrim(List<Path> opts) {
        opts.sort((a, b) -> Double.compare(b.score, a.score));
        Set<String> seen = new HashSet<>();
        int write = 0;
        for (int i = 0; i < opts.size(); i++) {
            Path p = opts.get(i);
            if (!seen.add(p.hanzi)) continue;
            opts.set(write++, p);
            if (write >= KEEP_PER_STATE) break;
        }
        while (opts.size() > write) opts.remove(opts.size() - 1);
    }

    private double learnedBoost(String hanzi) {
        if (hanzi == null || hanzi.isEmpty()) return 0.0;
        Double v = mLearned.get(hanzi);
        double boost = v == null ? 0.0 : v;
        if (hanzi.length() >= 2 && mComposing.length() > 0) {
            for (int i = 0; i + 1 < hanzi.length(); i++) {
                Double b = mLearned.get(hanzi.substring(i, i + 2));
                if (b != null) boost += b * 0.5;
            }
        }
        return boost;
    }

    private void learn(String hanzi) {
        if (hanzi == null || hanzi.isEmpty()) return;
        Double cur = mLearned.get(hanzi);
        double next = (cur == null ? 0.0 : cur) + LEARNED_STEP;
        if (next > LEARNED_MAX) next = LEARNED_MAX;
        mLearned.put(hanzi, next);
    }

    private void onCandidateChosen(int index) {
        if (index < 0 || index >= mCandidates.size()) return;
        Candidate c = mCandidates.get(index);
        learn(c.hanzi);
        commitCandidate(c);
    }

    private void commitBest() {
        if (!mCandidates.isEmpty()) {
            commitCandidate(mCandidates.get(0));
        } else {
            flushRaw();
        }
    }

    private void commitCandidate(Candidate c) {
        InputConnection conn = currentConnection();
        if (conn != null && c.hanzi != null && !c.hanzi.isEmpty()) {
            conn.beginBatchEdit();
            conn.commitText(c.hanzi, 1);
            conn.endBatchEdit();
        }
        if (c.covered >= mComposing.length()) {
            clearComposing();
        } else {
            mComposing.delete(0, c.covered);
        }
        refreshChips();
    }

    private void flushBestOrRaw() {
        if (!mCandidates.isEmpty()) {
            for (Candidate c : mCandidates) {
                if (c.covered >= mComposing.length()) {
                    commitCandidate(c);
                    return;
                }
            }
            commitCandidate(mCandidates.get(0));
        } else {
            flushRaw();
        }
    }

    private void flushRaw() {
        if (mComposing.length() == 0) return;
        InputConnection conn = currentConnection();
        if (conn != null) {
            conn.commitText(mComposing.toString(), 1);
        }
        clearComposing();
        refreshChips();
    }

    private void clearComposing() {
        mComposing.setLength(0);
        mCandidates.clear();
        if (mPinyinComposingBar != null) mPinyinComposingBar.setVisibility(View.GONE);
        clearChips();
    }

    private void clearChips() {
        for (TextView chip : mChips) {
            if (chip == null) continue;
            chip.setText("");
            chip.setOnClickListener(null);
            chip.setClickable(false);
        }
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

    private void hideBar() {
        if (mSuggestionBar != null && mSuggestionBar.getVisibility() != View.GONE) {
            mSuggestionBar.setVisibility(View.GONE);
        }
    }
}
