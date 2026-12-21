package de.danoeh.antennapod.ui.screen.preferences;

import android.os.Bundle;

import androidx.preference.Preference;
import androidx.preference.SwitchPreferenceCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.List;

import de.danoeh.antennapod.R;
import de.danoeh.antennapod.transcription.ModelCatalog;
import de.danoeh.antennapod.transcription.ModelManager;
import de.danoeh.antennapod.transcription.TranscriptionPreferences;
import de.danoeh.antennapod.ui.preferences.screen.AnimatedPreferenceFragment;

public class TranscriptionPreferencesFragment extends AnimatedPreferenceFragment {
    private static final String PREF_ENABLED = "prefTranscriptionEnabled";
    private static final String PREF_AUTO_DETECT = "prefTranscriptionAutoDetect";
    private static final String PREF_DEFAULT_MODEL = "prefTranscriptionDefaultModel";
    private static final String PREF_MANAGE_MODELS = "prefTranscriptionManageModels";

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        addPreferencesFromResource(R.xml.preferences_transcription);

        SwitchPreferenceCompat enabled = findPreference(PREF_ENABLED);
        if (enabled != null) {
            enabled.setChecked(TranscriptionPreferences.isEnabled());
            enabled.setOnPreferenceChangeListener((preference, newValue) -> {
                TranscriptionPreferences.setEnabled((Boolean) newValue);
                return true;
            });
        }

        SwitchPreferenceCompat autoDetect = findPreference(PREF_AUTO_DETECT);
        if (autoDetect != null) {
            autoDetect.setChecked(TranscriptionPreferences.isAutoDetect());
            autoDetect.setOnPreferenceChangeListener((preference, newValue) -> {
                TranscriptionPreferences.setAutoDetect((Boolean) newValue);
                return true;
            });
        }

        Preference defaultModel = findPreference(PREF_DEFAULT_MODEL);
        if (defaultModel != null) {
            updateDefaultModelSummary(defaultModel);
            defaultModel.setOnPreferenceClickListener(preference -> {
                showDefaultModelDialog(defaultModel);
                return true;
            });
        }

        Preference manageModels = findPreference(PREF_MANAGE_MODELS);
        if (manageModels != null) {
            manageModels.setOnPreferenceClickListener(preference -> {
                getParentFragmentManager().beginTransaction()
                        .replace(R.id.settingsContainer, new LanguageModelsFragment())
                        .addToBackStack(getString(R.string.ai_transcription_manage_models_label))
                        .commit();
                return true;
            });
        }
    }

    @Override
    public void onStart() {
        super.onStart();
        ((PreferenceActivity) requireActivity()).getSupportActionBar()
                .setTitle(R.string.ai_transcript_pref);
        Preference defaultModel = findPreference(PREF_DEFAULT_MODEL);
        if (defaultModel != null) {
            updateDefaultModelSummary(defaultModel);
        }
    }

    private void updateDefaultModelSummary(Preference preference) {
        String packId = TranscriptionPreferences.getDefaultPackId();
        ModelCatalog.LanguagePack pack = packId != null
                ? ModelCatalog.getPack(packId) : null;
        preference.setSummary(pack != null ? pack.getDisplayName()
                : getString(R.string.ai_transcription_default_model_none));
    }

    private void showDefaultModelDialog(Preference preference) {
        List<String> packIds = ModelManager.getDownloadedPackIds(requireContext());
        String[] labels = new String[packIds.size() + 1];
        int checked = packIds.indexOf(TranscriptionPreferences.getDefaultPackId());
        int checkedPosition = checked >= 0 ? checked : packIds.size();
        for (int i = 0; i < packIds.size(); i++) {
            ModelCatalog.LanguagePack pack = ModelCatalog.getPack(packIds.get(i));
            labels[i] = pack != null ? pack.getDisplayName() : packIds.get(i);
        }
        labels[packIds.size()] = getString(R.string.ai_transcription_default_model_none);

        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.ai_transcription_default_model_label)
                .setSingleChoiceItems(labels, checkedPosition, (dialog, which) -> {
                    if (which < packIds.size()) {
                        TranscriptionPreferences.setDefaultPackId(packIds.get(which));
                    } else {
                        TranscriptionPreferences.setDefaultPackId(null);
                    }
                    updateDefaultModelSummary(preference);
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.cancel_label, null)
                .show();
    }
}
