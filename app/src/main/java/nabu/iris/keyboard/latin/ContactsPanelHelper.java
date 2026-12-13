/*
 * Copyright (C) 2026 Latin IME Customizer
 */

package nabu.iris.keyboard.latin;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.util.Log;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import nabu.iris.keyboard.R;
import nabu.iris.keyboard.latin.settings.Settings;

/**
 * Manages the in-keyboard contact panel: search, Perfil display and save.
 */
public final class ContactsPanelHelper {

    private static final class Contact {
        final String id;
        final String name;
        final String app;
        final String perfil;
        Contact(String id, String name, String app, String perfil) {
            this.id = id; this.name = name; this.app = app; this.perfil = perfil;
        }
    }

    private final ClipboardBarController mController;
    private final Context mContext;
    private final View mPanel;

    private static final String TAG = "ContactsPanel";

    // Search UI
    private final EditText mSearchInput;
    private final TextView mStatusText;
    private final ScrollView mListScroll;
    private final LinearLayout mListContainer;

    // Editor UI
    private final LinearLayout mEditorContainer;
    private final TextView mSelectedName;
    private final EditText mPerfilInput;
    private final TextView mBackBtn;
    private final TextView mSaveBtn;

    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final OkHttpClient mHttp = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build();

    private List<Contact> mAllContacts = new ArrayList<>();
    private Contact mSelectedContact = null;
    private boolean mLoaded = false;
    private boolean mLoading = false;

    public ContactsPanelHelper(ClipboardBarController controller, View inputView) {
        mController = controller;
        mContext = controller.getContext();
        mPanel = inputView.findViewById(R.id.contacts_panel);

        mSearchInput = mPanel.findViewById(R.id.contacts_search);
        mStatusText = mPanel.findViewById(R.id.contacts_status);
        mListScroll = mPanel.findViewById(R.id.contacts_list_scroll);
        mListContainer = mPanel.findViewById(R.id.contacts_list_container);
        mEditorContainer = mPanel.findViewById(R.id.contacts_editor_container);
        mSelectedName = mPanel.findViewById(R.id.contacts_selected_name);
        mPerfilInput = mPanel.findViewById(R.id.contacts_perfil_input);
        mBackBtn = mPanel.findViewById(R.id.contacts_back_btn);
        mSaveBtn = mPanel.findViewById(R.id.contacts_save_btn);

        mBackBtn.setOnClickListener(v -> showList());
        mSaveBtn.setOnClickListener(v -> savePerfil());

        if (mStatusText != null) {
            mStatusText.setOnClickListener(v -> {
                if (!mLoaded && !mLoading) { mLoading = false; loadContacts(); }
            });
        }

        mController.configureSimulatedInput(mSearchInput);
        mController.configureSimulatedInput(mPerfilInput);

        mSearchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) { filterList(s.toString()); }
            @Override public void afterTextChanged(Editable s) {}
        });
    }

    public EditText getSearchInput() {
        return mSearchInput;
    }

    public EditText getPerfilInput() {
        return mPerfilInput;
    }

    public void onPanelShown() {
        showList();
        if (!mLoaded) loadContacts();
    }

    private void loadContacts() {
        if (mLoaded || mLoading) return;
        android.content.SharedPreferences prefs =
                nabu.iris.keyboard.compat.PreferenceManagerCompat.getDeviceSharedPreferences(mContext);
        final String backendUrl = normalizeBaseUrl(Settings.readContactsBackendUrl(prefs));
        final String token = normalizeToken(Settings.readContactsApiToken(prefs));

        if (token.isEmpty()) {
            setStatus("Set the Contacts API Token in keyboard settings, then tap to retry.");
            return;
        }
        if (backendUrl.isEmpty()) {
            setStatus("Set the Contacts Backend URL in keyboard settings, then tap to retry.");
            return;
        }

        mLoading = true;
        setStatus("Loading\u2026");
        mExecutor.execute(() -> {
            try {
                Request req = new Request.Builder()
                        .url(backendUrl + "/api/keyboard/girls")
                        .header("Authorization", "Bearer " + token)
                        .header("Accept", "application/json")
                        .get()
                        .build();
                try (Response resp = mHttp.newCall(req).execute()) {
                    final String body = resp.body() != null ? resp.body().string() : "";
                    if (!resp.isSuccessful()) {
                        final String msg = httpErrorMessage(resp.code(), body);
                        mMainHandler.post(() -> { mLoading = false; setStatus(msg + " Tap to retry."); });
                        return;
                    }
                    final List<Contact> contacts = parseContacts(body);
                    mMainHandler.post(() -> {
                        mLoading = false;
                        mAllContacts = contacts;
                        mLoaded = true;
                        setStatus(contacts.isEmpty() ? "No contacts returned by the server." : "");
                        filterList(mSearchInput.getText().toString());
                        if (mListScroll != null) mListScroll.scrollTo(0, 0);
                    });
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to load contacts", e);
                mMainHandler.post(() -> {
                    mLoading = false;
                    setStatus("Network error: " + safeMessage(e) + " Tap to retry.");
                });
            }
        });
    }

    private static final String DEFAULT_BACKEND_URL =
            "https://administracao-social.gabrielmedeirosn05.workers.dev";

    private static String normalizeBaseUrl(String raw) {
        if (raw == null || raw.trim().isEmpty()) return DEFAULT_BACKEND_URL;
        String url = raw.trim();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        if (url.isEmpty()) return DEFAULT_BACKEND_URL;
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://" + url;
        if (url.endsWith("/api/keyboard/girls")) {
            url = url.substring(0, url.length() - "/api/keyboard/girls".length());
            while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    private static String normalizeToken(String raw) {
        if (raw == null) return "";
        String token = raw.trim();
        if (token.regionMatches(true, 0, "Bearer ", 0, 7)) token = token.substring(7).trim();
        return token;
    }

    private static List<Contact> parseContacts(String json) throws Exception {
        List<Contact> contacts = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return contacts;
        String trimmed = json.trim();
        JSONArray arr;
        if (trimmed.startsWith("[")) {
            arr = new JSONArray(trimmed);
        } else {
            JSONObject root = new JSONObject(trimmed);
            arr = root.optJSONArray("girls");
            if (arr == null) arr = root.optJSONArray("contacts");
            if (arr == null) arr = root.optJSONArray("data");
            if (arr == null) return contacts;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject obj = arr.getJSONObject(i);
            contacts.add(new Contact(
                    obj.optString("id"),
                    obj.optString("name"),
                    obj.optString("app"),
                    obj.optString("perfil")
            ));
        }
        return contacts;
    }

    private static String httpErrorMessage(int code, String body) {
        String serverMsg = extractErrorMessage(body);
        if (code == 401) return "Invalid API token." + (serverMsg.isEmpty() ? "" : " " + serverMsg);
        if (code == 404) return "Contacts endpoint not found (404)." + (serverMsg.isEmpty() ? "" : " " + serverMsg);
        if (!serverMsg.isEmpty()) return "Error " + code + ": " + serverMsg;
        return "Error " + code;
    }

    private static String extractErrorMessage(String body) {
        if (body == null || body.trim().isEmpty()) return "";
        try {
            JSONObject obj = new JSONObject(body.trim());
            String msg = obj.optString("error");
            if (msg == null || msg.isEmpty()) msg = obj.optString("message");
            return msg == null ? "" : msg.trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String safeMessage(Exception e) {
        String msg = e.getMessage();
        return (msg == null || msg.trim().isEmpty()) ? e.getClass().getSimpleName() : msg.trim();
    }

    private void filterList(String query) {
        mListContainer.removeAllViews();
        if (!mLoaded) {
            if (mLoading) {
                TextView loading = new TextView(mContext);
                loading.setText("Loading contacts\u2026");
                loading.setTextSize(12);
                loading.setPadding(dp(8), dp(10), dp(8), 0);
                mListContainer.addView(loading);
            }
            return;
        }
        String q = query.trim().toLowerCase();
        int shown = 0;
        for (Contact c : mAllContacts) {
            if (!q.isEmpty() && !c.name.toLowerCase().contains(q) && !c.app.toLowerCase().contains(q)) continue;
            if (shown >= 20) break;
            mListContainer.addView(buildContactRow(c));
            shown++;
        }
        if (shown == 0 && mLoaded) {
            TextView empty = new TextView(mContext);
            empty.setText(q.isEmpty() ? "No contacts." : "No results for \u201c" + query + "\u201d.");
            empty.setTextSize(12);
            empty.setPadding(mController.dpToPx(8), mController.dpToPx(8), mController.dpToPx(8), 0);
            mListContainer.addView(empty);
        }
    }

    private View buildContactRow(Contact contact) {
        LinearLayout row = new LinearLayout(mContext);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, mController.dpToPx(40));
        row.setLayoutParams(lp);
        row.setPadding(mController.dpToPx(8), 0, mController.dpToPx(8), 0);

        TypedValue outValue = new TypedValue();
        mContext.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, outValue, true);
        row.setBackgroundResource(outValue.resourceId);
        row.setClickable(true);
        row.setFocusable(true);

        TextView name = new TextView(mContext);
        name.setText(contact.name);
        name.setTextSize(13);
        name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        name.setLayoutParams(nameLp);

        TextView app = new TextView(mContext);
        app.setText(contact.app);
        app.setTextSize(11);
        app.setAlpha(0.6f);
        app.setSingleLine(true);

        row.addView(name);
        row.addView(app);

        row.setOnClickListener(v -> openEditor(contact));
        return row;
    }

    private void openEditor(Contact contact) {
        mSelectedContact = contact;
        mSelectedName.setText(contact.name + (contact.app.isEmpty() ? "" : "  \u00b7  " + contact.app));
        mPerfilInput.setText(contact.perfil);
        mPerfilInput.setSelection(contact.perfil.length());
        mListScroll.setVisibility(View.GONE);
        mEditorContainer.setVisibility(View.VISIBLE);
        mSearchInput.setEnabled(false);
        mController.setActiveInput(mPerfilInput);
    }

    private void showList() {
        mSelectedContact = null;
        mEditorContainer.setVisibility(View.GONE);
        mListScroll.setVisibility(View.VISIBLE);
        mSearchInput.setEnabled(true);
        if (mLoaded) setStatus("");
        mController.setActiveInput(mSearchInput);
        filterList(mSearchInput.getText().toString());
    }

    private int dp(int value) {
        return mController.dpToPx(value);
    }

    public void savePerfil() {
        if (mSelectedContact == null) return;
        android.content.SharedPreferences prefs =
                nabu.iris.keyboard.compat.PreferenceManagerCompat.getDeviceSharedPreferences(mContext);
        final String backendUrl = normalizeBaseUrl(Settings.readContactsBackendUrl(prefs));
        final String token = normalizeToken(Settings.readContactsApiToken(prefs));
        final String newPerfil = mPerfilInput.getText().toString();
        final String contactId = mSelectedContact.id;

        if (token.isEmpty() || backendUrl.isEmpty()) {
            setStatus("Set Backend URL and API Token in keyboard settings.");
            return;
        }

        setStatus("Saving\u2026");
        mSaveBtn.setEnabled(false);

        mExecutor.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("perfil", newPerfil);
                RequestBody reqBody = RequestBody.create(
                        body.toString(), MediaType.get("application/json; charset=utf-8"));
                Request req = new Request.Builder()
                        .url(backendUrl + "/api/keyboard/girls/" + encodePathSegment(contactId))
                        .header("Authorization", "Bearer " + token)
                        .header("Accept", "application/json")
                        .patch(reqBody)
                        .build();
                try (Response resp = mHttp.newCall(req).execute()) {
                    final int code = resp.code();
                    final String respBody = resp.body() != null ? resp.body().string() : "";
                    mMainHandler.post(() -> {
                        mSaveBtn.setEnabled(true);
                        if (resp.isSuccessful()) {
                            for (int i = 0; i < mAllContacts.size(); i++) {
                                if (mAllContacts.get(i).id.equals(contactId)) {
                                    mAllContacts.set(i, new Contact(
                                            mAllContacts.get(i).id,
                                            mAllContacts.get(i).name,
                                            mAllContacts.get(i).app,
                                            newPerfil
                                    ));
                                    break;
                                }
                            }
                            setStatus("Saved \u2713");
                            mMainHandler.postDelayed(() -> showList(), 800);
                        } else {
                            setStatus("Save failed: " + httpErrorMessage(code, respBody));
                        }
                    });
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to save perfil", e);
                mMainHandler.post(() -> {
                    mSaveBtn.setEnabled(true);
                    setStatus("Save failed: " + safeMessage(e));
                });
            }
        });
    }

    private static String encodePathSegment(String value) {
        return okhttp3.HttpUrl.Companion.get("https://example.invalid/")
                .newBuilder()
                .addPathSegment(value == null ? "" : value)
                .build()
                .encodedPath()
                .substring(1);
    }

    private void setStatus(String msg) {
        if (mStatusText != null) {
            mStatusText.setText(msg);
            mStatusText.setVisibility(msg.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    public void invalidateCache() {
        mLoaded = false;
        mAllContacts.clear();
    }

    public void applyTheming(int accentColor, boolean isDark) {
        if (mPanel != null) {
            mPanel.setBackgroundColor(mController.getKeyboardBackgroundColor());
        }
        int textColor = isDark ? Color.WHITE : 0xFF1D1B20;
        int hintColor = isDark ? 0x88FFFFFF : 0x88000000;
        int borderColor = isDark ? 0x2EFFFFFF : 0x1E000000;

        if (mSearchInput != null) {
            mSearchInput.setTextColor(textColor);
            mSearchInput.setHintTextColor(hintColor);
            GradientDrawable searchBg = new GradientDrawable();
            searchBg.setShape(GradientDrawable.RECTANGLE);
            searchBg.setCornerRadius(mController.dpToPx(10));
            searchBg.setColor(isDark ? 0x14FFFFFF : 0x08000000);
            boolean searchActive = mController.getActiveInput() == mSearchInput;
            searchBg.setStroke(mController.dpToPx(searchActive ? 2 : 1),
                    searchActive ? accentColor : borderColor);
            mSearchInput.setBackground(searchBg);
        }
        if (mStatusText != null) {
            mStatusText.setTextColor(hintColor);
        }
        if (mSelectedName != null) {
            mSelectedName.setTextColor(textColor);
        }
        if (mPerfilInput != null) {
            mPerfilInput.setTextColor(textColor);
            mPerfilInput.setHintTextColor(hintColor);
            GradientDrawable editorBg = new GradientDrawable();
            editorBg.setShape(GradientDrawable.RECTANGLE);
            editorBg.setCornerRadius(mController.dpToPx(8));
            editorBg.setColor(isDark ? 0x14FFFFFF : 0x08000000);
            boolean perfilActive = mController.getActiveInput() == mPerfilInput;
            editorBg.setStroke(mController.dpToPx(perfilActive ? 2 : 1),
                    perfilActive ? accentColor : borderColor);
            mPerfilInput.setBackground(editorBg);
        }
        styleButton(mBackBtn, false, accentColor, isDark);
        styleButton(mSaveBtn, true, accentColor, isDark);
        // Apply text color to all contact rows
        for (int i = 0; i < mListContainer.getChildCount(); i++) {
            View child = mListContainer.getChildAt(i);
            if (child instanceof LinearLayout) {
                LinearLayout row = (LinearLayout) child;
                if (row.getChildCount() > 0 && row.getChildAt(0) instanceof TextView) {
                    ((TextView) row.getChildAt(0)).setTextColor(textColor);
                }
            } else if (child instanceof TextView) {
                ((TextView) child).setTextColor(hintColor);
            }
        }
    }

    private void styleButton(TextView btn, boolean primary, int accentColor, boolean isDark) {
        if (btn == null) return;
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(mController.dpToPx(14));
        if (primary) {
            bg.setColor(mController.getTranslucentColor(accentColor, 24));
            bg.setStroke(mController.dpToPx(1), mController.getTranslucentColor(accentColor, 60));
            btn.setTextColor(accentColor);
        } else {
            bg.setColor(isDark ? 0x14FFFFFF : 0x08000000);
            bg.setStroke(mController.dpToPx(1), isDark ? 0x20FFFFFF : 0x14000000);
            btn.setTextColor(isDark ? 0xCCFFFFFF : 0x88000000);
        }
        btn.setBackground(bg);
    }
}
