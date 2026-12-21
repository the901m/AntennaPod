package de.danoeh.antennapod.ui.screen.preferences;

import android.content.Context;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import de.danoeh.antennapod.R;
import de.danoeh.antennapod.databinding.FragmentLanguageModelsBinding;
import de.danoeh.antennapod.databinding.TranscriptionModelItemBinding;
import de.danoeh.antennapod.transcription.ModelCatalog;
import de.danoeh.antennapod.transcription.ModelManager;
import de.danoeh.antennapod.transcription.TranscriptionEngine;
import de.danoeh.antennapod.transcription.TranscriptionPreferences;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lists the tinyasr language packs and lets the user download and delete them.
 */
public class LanguageModelsFragment extends Fragment {
    private FragmentLanguageModelsBinding viewBinding;
    private ModelAdapter adapter;
    private final ExecutorService downloadExecutor = Executors.newSingleThreadExecutor();

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        viewBinding = FragmentLanguageModelsBinding.inflate(inflater, container, false);
        adapter = new ModelAdapter(requireContext());
        viewBinding.modelList.setLayoutManager(new LinearLayoutManager(getContext()));
        viewBinding.modelList.setAdapter(adapter);
        return viewBinding.getRoot();
    }

    @Override
    public void onStart() {
        super.onStart();
        ((PreferenceActivity) requireActivity()).getSupportActionBar()
                .setTitle(R.string.ai_transcription_manage_models_label);
        adapter.refresh();
        updateStorageSummary();
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        downloadExecutor.shutdownNow();
    }

    private void updateStorageSummary() {
        viewBinding.storageSummary.setText(getString(R.string.ai_transcription_models_storage,
                ModelManager.formatMegabytes(ModelManager.getUsedBytes(requireContext()))));
    }

    private class ModelAdapter extends RecyclerView.Adapter<PackViewHolder> {
        private final List<ModelCatalog.LanguagePack> packs = ModelCatalog.getPacks();
        private final Context context;

        ModelAdapter(Context context) {
            this.context = context;
        }

        void refresh() {
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public PackViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new PackViewHolder(TranscriptionModelItemBinding
                    .inflate(LayoutInflater.from(context), parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull PackViewHolder holder, int position) {
            ModelCatalog.LanguagePack pack = packs.get(position);
            holder.bind(pack);
        }

        @Override
        public int getItemCount() {
            return packs.size();
        }
    }

    private class PackViewHolder extends RecyclerView.ViewHolder {
        private final TranscriptionModelItemBinding itemBinding;

        PackViewHolder(TranscriptionModelItemBinding binding) {
            super(binding.getRoot());
            this.itemBinding = binding;
        }

        void bind(ModelCatalog.LanguagePack pack) {
            itemBinding.modelName.setText(pack.getDisplayName());
            itemBinding.modelLanguages.setText(
                    getString(R.string.ai_transcription_pack_covers, pack.getDisplayName()));

            boolean downloaded = ModelManager.isPackDownloaded(requireContext(), pack.id);
            long size = ModelManager.getPackFile(requireContext(), pack.id).length();
            itemBinding.modelStatus.setText(downloaded
                    ? getString(R.string.ai_transcription_downloaded, ModelManager.formatMegabytes(size))
                    : getString(R.string.ai_transcription_approximate_size));
            itemBinding.btnDownload.setVisibility(downloaded ? View.GONE : View.VISIBLE);
            itemBinding.btnDelete.setVisibility(downloaded ? View.VISIBLE : View.GONE);
            itemBinding.downloadProgress.setVisibility(View.GONE);

            itemBinding.btnDownload.setOnClickListener(v -> downloadPack(pack));
            itemBinding.btnDelete.setOnClickListener(v -> confirmDelete(pack));
        }

        private void downloadPack(ModelCatalog.LanguagePack pack) {
            itemBinding.btnDownload.setVisibility(View.GONE);
            itemBinding.downloadProgress.setVisibility(View.VISIBLE);
            final android.content.Context context = requireContext();
            if (!downloadExecutor.isShutdown()) {
                downloadExecutor.execute(() -> ModelManager.downloadPack(context, pack.id,
                        new ModelManager.DownloadListener() {
                            @Override
                            public void onProgress(int percent, String message) {
                                runOnUiThread(() ->
                                        itemBinding.downloadProgress.setProgress(percent));
                            }

                            @Override
                            public void onFinished(@Nullable Exception error) {
                                if (error == null) {
                                    // Download the small auxiliary models (VAD and language
                                    // identification) together with the pack, so that the
                                    // first transcription does not need to download anything.
                                    ModelManager.ensureAuxModels(context);
                                }
                                runOnUiThread(() -> {
                                    adapter.refresh();
                                    updateStorageSummary();
                                    if (error != null) {
                                        new MaterialAlertDialogBuilder(requireContext())
                                                .setTitle(R.string.ai_transcription_download_failed)
                                                .setMessage(error.getMessage())
                                                .setPositiveButton(android.R.string.ok, null)
                                                .show();
                                    }
                                });
                            }
                        }));
            }
        }

        private void confirmDelete(ModelCatalog.LanguagePack pack) {
            if (TranscriptionEngine.getInstance(requireContext()).isBusy()) {
                new MaterialAlertDialogBuilder(requireContext())
                        .setMessage(R.string.ai_transcription_delete_failed_running)
                        .setPositiveButton(android.R.string.ok, null)
                        .show();
                return;
            }
            new MaterialAlertDialogBuilder(requireContext())
                    .setMessage(getString(R.string.ai_transcription_delete_confirm, pack.getDisplayName()))
                    .setPositiveButton(R.string.delete_label, (dialog, which) -> {
                        ModelManager.deletePack(requireContext(), pack.id);
                        if (pack.id.equals(TranscriptionPreferences.getDefaultPackId())) {
                            TranscriptionPreferences.setDefaultPackId(null);
                        }
                        adapter.refresh();
                        updateStorageSummary();
                    })
                    .setNegativeButton(R.string.cancel_label, null)
                    .show();
        }

        private void runOnUiThread(Runnable runnable) {
            View view = getView();
            if (view != null) {
                view.post(runnable);
            }
        }
    }
}
