package com.gushu.longvc;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

public final class DeviceCatalogActivity extends Activity {
    private record Profile(String manufacturer, String brand, String model, String marketName, String device) {
        String title() {
            return marketName.isEmpty() ? model : marketName;
        }

        String searchText() {
            return String.join(" ", manufacturer, brand, model, marketName, device).toLowerCase(Locale.ROOT);
        }
    }

    private List<Profile> profiles;
    private List<Profile> visibleProfiles = List.of();
    private int lastRandomIndex = -1;
    private TextView count;

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(LongVcApplication.themedContext(base));
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_device_catalog);
        findViewById(R.id.catalog_back).setOnClickListener(view -> finish());
        View root = findViewById(R.id.catalog_root);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets visible = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(visible.left, visible.top, visible.right, visible.bottom);
                return WindowInsets.CONSUMED;
            });
            root.requestApplyInsets();
        }

        count = findViewById(R.id.catalog_count);
        TextView empty = findViewById(R.id.catalog_empty);
        EditText search = findViewById(R.id.catalog_search);
        View random = findViewById(R.id.catalog_random);
        ListView list = findViewById(R.id.catalog_list);
        ProfileAdapter adapter = new ProfileAdapter();
        list.setAdapter(adapter);
        list.setEmptyView(empty);
        try {
            profiles = loadProfiles();
        } catch (IOException | JSONException failure) {
            empty.setText(R.string.catalog_load_failed);
            return;
        }
        filter("", adapter);
        search.setEnabled(true);
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
                filter(text.toString(), adapter);
                list.setSelection(0);
            }

            @Override
            public void afterTextChanged(Editable text) {}
        });
        list.setOnItemClickListener((parent, view, position, id) -> showProfile(adapter.getItem(position)));
        random.setEnabled(true);
        random.setOnClickListener(view -> {
            int bound = profiles.size() - (lastRandomIndex >= 0 && profiles.size() > 1 ? 1 : 0);
            int index = ThreadLocalRandom.current().nextInt(bound);
            if (bound < profiles.size() && index >= lastRandomIndex) index++;
            lastRandomIndex = index;
            showProfile(profiles.get(index));
        });
    }

    private List<Profile> loadProfiles() throws IOException, JSONException {
        StringBuilder json = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                getAssets().open("device-catalog/catalog.json"), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) json.append(line);
        }
        JSONObject catalog = new JSONObject(json.toString());
        JSONArray records = catalog.getJSONArray("profiles");
        if (catalog.getInt("schema") != 1 || records.length() == 0) {
            throw new JSONException("Unsupported or empty device catalog");
        }
        List<Profile> models = new ArrayList<>(records.length());
        for (int i = 0; i < records.length(); i++) {
            JSONArray row = records.getJSONArray(i);
            models.add(new Profile(row.getString(0), row.getString(1), row.getString(2),
                    row.getString(3), row.getString(4)));
        }
        return models;
    }

    private void filter(String input, ProfileAdapter adapter) {
        String[] words = input.trim().toLowerCase(Locale.ROOT).split("\\s+");
        List<Profile> matches = new ArrayList<>();
        for (Profile profile : profiles) {
            String fields = profile.searchText();
            boolean match = true;
            for (String word : words) {
                if (!fields.contains(word)) {
                    match = false;
                    break;
                }
            }
            if (match) matches.add(profile);
        }
        visibleProfiles = matches;
        count.setText(getString(R.string.catalog_count, matches.size(), profiles.size()));
        adapter.notifyDataSetChanged();
    }

    private void showProfile(Profile profile) {
        String detail = getString(R.string.catalog_profile_details, profile.brand(), profile.manufacturer(),
                profile.model(), profile.device().isEmpty() ? getString(R.string.catalog_missing) : profile.device());
        new AlertDialog.Builder(this)
                .setTitle(profile.title())
                .setMessage(detail)
                .setNegativeButton(R.string.catalog_close, null)
                .setPositiveButton(R.string.catalog_copy_model, (dialog, which) -> {
                    ClipboardManager clipboard = getSystemService(ClipboardManager.class);
                    if (clipboard == null) return;
                    clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.catalog_model), profile.model()));
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                        Toast.makeText(this, R.string.catalog_model_copied, Toast.LENGTH_SHORT).show();
                    }
                })
                .show();
    }

    private final class ProfileAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return visibleProfiles.size();
        }

        @Override
        public Profile getItem(int position) {
            return visibleProfiles.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View recycled, ViewGroup parent) {
            View row = recycled == null
                    ? getLayoutInflater().inflate(android.R.layout.simple_list_item_2, parent, false)
                    : recycled;
            Profile profile = getItem(position);
            TextView title = row.findViewById(android.R.id.text1);
            TextView subtitle = row.findViewById(android.R.id.text2);
            title.setText(profile.title());
            subtitle.setText(profile.device().isEmpty()
                    ? getString(R.string.catalog_summary, profile.brand(), profile.model())
                    : getString(R.string.catalog_summary_code, profile.brand(), profile.model(), profile.device()));
            return row;
        }
    }
}
