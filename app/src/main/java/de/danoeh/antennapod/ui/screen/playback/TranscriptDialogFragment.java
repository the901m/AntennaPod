package de.danoeh.antennapod.ui.screen.playback;

import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Build;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.DialogFragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.LinearSmoothScroller;
import androidx.recyclerview.widget.RecyclerView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import de.danoeh.antennapod.R;
import de.danoeh.antennapod.databinding.TranscriptDialogBinding;
import de.danoeh.antennapod.event.MessageEvent;
import de.danoeh.antennapod.event.PlayerStatusEvent;
import de.danoeh.antennapod.event.playback.PlaybackPositionEvent;
import de.danoeh.antennapod.model.feed.FeedMedia;
import de.danoeh.antennapod.model.feed.Transcript;
import de.danoeh.antennapod.model.feed.TranscriptSegment;
import de.danoeh.antennapod.playback.service.PlaybackController;
import de.danoeh.antennapod.storage.database.DBReader;
import de.danoeh.antennapod.storage.preferences.PlaybackPreferences;
import de.danoeh.antennapod.transcription.ModelCatalog;
import de.danoeh.antennapod.transcription.ModelManager;
import de.danoeh.antennapod.transcription.TranscriptUpdateEvent;
import de.danoeh.antennapod.transcription.TranscriptionEngine;
import de.danoeh.antennapod.transcription.TranscriptionPreferences;
import de.danoeh.antennapod.ui.transcript.TranscriptUtils;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.schedulers.Schedulers;
import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class TranscriptDialogFragment extends DialogFragment
        implements TranscriptAdapter.SegmentClickListener {
    public static final String TAG = "TranscriptFragment";
    private static final String ARG_AI_MODE = "aiMode";

    private TranscriptDialogBinding viewBinding;
    private Disposable disposable;
    private FeedMedia media;
    private Transcript transcript;
    private TranscriptAdapter adapter = null;
    private boolean doInitialScroll = true;
    private LinearLayoutManager layoutManager;
    private boolean aiMode = false;
    private final ExecutorService downloadExecutor = Executors.newSingleThreadExecutor();

    /**
     * Creates a transcript dialog that immediately starts on-device AI transcription
     * if the episode has no embedded transcript.
     */
    public static TranscriptDialogFragment newInstance(boolean aiMode) {
        TranscriptDialogFragment fragment = new TranscriptDialogFragment();
        Bundle args = new Bundle();
        args.putBoolean(ARG_AI_MODE, aiMode);
        fragment.setArguments(args);
        return fragment;
    }

    @Override
    public void onResume() {
        ViewGroup.LayoutParams params;
        params = getDialog().getWindow().getAttributes();
        params.width = WindowManager.LayoutParams.MATCH_PARENT;
        getDialog().getWindow().setAttributes((WindowManager.LayoutParams) params);
        super.onResume();
    }

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        if (getArguments() != null) {
            aiMode = getArguments().getBoolean(ARG_AI_MODE, false);
        }
        viewBinding = TranscriptDialogBinding.inflate(getLayoutInflater());
        layoutManager = new LinearLayoutManager(getContext());
        viewBinding.transcriptList.setLayoutManager(layoutManager);

        adapter = new TranscriptAdapter(getContext(), this);
        viewBinding.transcriptList.setAdapter(adapter);
        viewBinding.transcriptList.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                super.onScrollStateChanged(recyclerView, newState);
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    viewBinding.followAudioCheckbox.setChecked(false);
                }
            }
        });

        viewBinding.toolbar.inflateMenu(R.menu.transcript);
        viewBinding.toolbar.setOnMenuItemClickListener(this::onMenuItemClick);

        viewBinding.followAudioCheckbox.setChecked(true);
        viewBinding.progLoading.setVisibility(View.VISIBLE);
        doInitialScroll = true;

        AlertDialog dialog = new MaterialAlertDialogBuilder(requireContext())
                .setView(viewBinding.getRoot())
                .setNegativeButton(R.string.close_label, null)
                .create();
        setMultiselectMode(false);
        return dialog;
    }

    private void setMultiselectMode(boolean multiselectMode) {
        adapter.setMultiselectMode(multiselectMode);
        viewBinding.toolbar.getMenu().findItem(R.id.action_copy).setVisible(multiselectMode);
        viewBinding.toolbar.getMenu().findItem(R.id.action_cancel_copy).setVisible(multiselectMode);
        viewBinding.toolbar.getMenu().findItem(R.id.action_select_all).setVisible(multiselectMode);
        viewBinding.toolbar.getMenu().findItem(R.id.action_refresh).setVisible(!multiselectMode);
        viewBinding.toolbar.getMenu().findItem(R.id.action_ai_transcript).setVisible(!multiselectMode);
        viewBinding.followAudioCheckbox.setChecked(!multiselectMode);
        updateAiMenuItems();
    }

    private void updateAiMenuItems() {
        boolean active = media != null
                && TranscriptionEngine.getInstance(requireContext()).isActiveFor(media.getId());
        MenuItem rest = viewBinding.toolbar.getMenu().findItem(R.id.action_transcribe_rest);
        MenuItem stop = viewBinding.toolbar.getMenu().findItem(R.id.action_stop_ai_transcript);
        if (rest != null) {
            rest.setVisible(active);
        }
        if (stop != null) {
            stop.setVisible(active);
        }
    }

    private void copySelectedText() {
        String selectedText = adapter.getSelectedText();
        ClipboardManager clipboardManager = ContextCompat.getSystemService(requireContext(), ClipboardManager.class);
        if (clipboardManager != null) {
            clipboardManager.setPrimaryClip(ClipData.newPlainText(getString(R.string.transcript), selectedText));
        }
        if (Build.VERSION.SDK_INT <= 32) {
            EventBus.getDefault().post(new MessageEvent(getString(R.string.copied_to_clipboard)));
        }
    }

    @Override
    public void onTranscriptClicked(int pos, TranscriptSegment segment) {
        if (adapter.isMultiselectMode()) {
            adapter.toggleSelection(pos);
        } else {
            long startTime = segment.getStartTime();
            long endTime = segment.getEndTime();

            scrollToPosition(pos);
            PlaybackController.bindToMedia3Service(getActivity(), controller -> {
                if (!(controller.getCurrentPosition() >= startTime
                        && controller.getCurrentPosition() <= endTime)) {
                    controller.seekTo(startTime);
                } else if (controller.isPlaying()) {
                    controller.pause();
                } else {
                    controller.play();
                }
            });
            adapter.notifyItemChanged(pos);
            viewBinding.followAudioCheckbox.setChecked(true);
        }
    }

    @Override
    public void onTranscriptLongClicked(int position, TranscriptSegment seg) {
        if (!adapter.isMultiselectMode()) {
            setMultiselectMode(true);
            adapter.toggleSelection(position);
        }
    }

    @Override
    public void onStart() {
        super.onStart();
        EventBus.getDefault().register(this);
        loadMediaInfo(false);
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onPlayerStatusEvent(PlayerStatusEvent event) {
        loadMediaInfo(false);
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onEventMainThread(PlaybackPositionEvent event) {
        if (aiMode && media != null && isAdded()) {
            TranscriptionEngine.getInstance(requireContext())
                    .onPlaybackPosition(media.getId(), event.getPosition());
        }
        if (transcript == null) {
            return;
        }
        int pos = transcript.findSegmentIndexBefore(event.getPosition());
        scrollToPosition(pos);
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onEventMainThread(TranscriptUpdateEvent event) {
        if (media == null || event.mediaId != media.getId() || !isAdded()) {
            return;
        }
        updateTranscriptionState(event);
    }

    private void loadMediaInfo(boolean forceRefresh) {
        if (disposable != null) {
            disposable.dispose();
        }
        final android.content.Context context = getContext();
        disposable = Maybe.create(emitter -> {
            FeedMedia media = DBReader.getFeedMedia(PlaybackPreferences.getCurrentlyPlayingFeedMediaId());
            if (media != null) {
                this.media = media;

                transcript = TranscriptUtils.loadTranscript(this.media, forceRefresh);
                if (transcript == null && context != null) {
                    // Fall back to a previously generated on-device transcript
                    transcript = ModelManager.loadTranscript(context, this.media.getId());
                    this.media.setTranscript(transcript);
                }
                doInitialScroll = true;
                emitter.onSuccess(this.media);
            } else {
                emitter.onComplete();
            }
        })
        .subscribeOn(Schedulers.computation())
        .observeOn(AndroidSchedulers.mainThread())
        .subscribe(media -> onMediaChanged((FeedMedia) media),
                error -> Log.e(TAG, Log.getStackTraceString(error)));
    }

    private void onMediaChanged(FeedMedia media) {
        if (media == null) {
            return;
        }
        this.media = media;

        if (!media.hasTranscript()) {
            TranscriptionEngine engine = TranscriptionEngine.getInstance(requireContext());
            if (engine.isActiveFor(media.getId())) {
                aiMode = true;
                viewBinding.progLoading.setVisibility(View.VISIBLE);
                updateAiMenuItems();
                return; // Updates arrive via TranscriptUpdateEvent
            }
            if (aiMode) {
                viewBinding.progLoading.setVisibility(View.VISIBLE);
                startAiTranscript();
                return;
            }
            dismiss();
            Toast.makeText(getContext(), R.string.no_transcript_label, Toast.LENGTH_LONG).show();
            return;
        }

        viewBinding.progLoading.setVisibility(View.GONE);
        adapter.setMedia(media);
    }

    /**
     * Starts (or reattaches to) live AI transcription from the current playback position.
     */
    private void startAiTranscript() {
        if (!isAdded() || media == null) {
            return;
        }
        if (!TranscriptionPreferences.isEnabled()) {
            Toast.makeText(getContext(), R.string.ai_transcript_pref, Toast.LENGTH_LONG).show();
            return;
        }
        String streamUrl = media.getStreamUrl();
        if (!media.isDownloaded() && (streamUrl == null || streamUrl.isEmpty())) {
            Toast.makeText(getContext(), R.string.ai_transcript_episode_downloaded_first,
                    Toast.LENGTH_LONG).show();
            dismiss();
            return;
        }
        aiMode = true;
        viewBinding.progLoading.setVisibility(View.VISIBLE);
        TranscriptionEngine engine = TranscriptionEngine.getInstance(requireContext());
        if (engine.isActiveFor(media.getId())) {
            updateAiMenuItems();
            return;
        }
        PlaybackController.bindToMedia3Service(getActivity(), controller ->
                engine.startLive(media, controller.getCurrentPosition()));
    }

    private void updateTranscriptionState(TranscriptUpdateEvent event) {
        updateAiMenuItems();
        switch (event.status) {
            case TranscriptUpdateEvent.STATUS_DOWNLOADING:
            case TranscriptUpdateEvent.STATUS_LOADING_MODEL:
                viewBinding.progLoading.setVisibility(View.VISIBLE);
                if (event.message != null) {
                    viewBinding.toolbar.setSubtitle(event.message);
                }
                break;
            case TranscriptUpdateEvent.STATUS_LIVE:
                viewBinding.progLoading.setVisibility(View.GONE);
                viewBinding.toolbar.setSubtitle(null);
                showPartial(event.partialText);
                applyTranscript(event.transcript);
                break;
            case TranscriptUpdateEvent.STATUS_FULL:
                viewBinding.progLoading.setVisibility(View.GONE);
                viewBinding.toolbar.setSubtitle(getString(R.string.ai_transcript_progress,
                        Math.round(event.progress < 0 ? 0 : event.progress * 100)));
                showPartial(null);
                applyTranscript(event.transcript);
                break;
            case TranscriptUpdateEvent.STATUS_NEEDS_MODEL:
                viewBinding.progLoading.setVisibility(View.GONE);
                offerModelDownload(event);
                break;
            case TranscriptUpdateEvent.STATUS_DONE:
                viewBinding.progLoading.setVisibility(View.GONE);
                viewBinding.toolbar.setSubtitle(null);
                showPartial(null);
                applyTranscript(event.transcript);
                updateAiMenuItems();
                break;
            default:
                viewBinding.progLoading.setVisibility(View.GONE);
                viewBinding.toolbar.setSubtitle(null);
                showPartial(null);
                updateAiMenuItems();
                if (event.message != null && isAdded()) {
                    Toast.makeText(getContext(),
                            getString(R.string.ai_transcript_error, event.message),
                            Toast.LENGTH_LONG).show();
                }
                if (transcript == null || transcript.getSegmentCount() == 0) {
                    dismiss();
                }
                break;
        }
    }

    private void showPartial(String text) {
        if (text == null || text.isEmpty()) {
            viewBinding.transcriptPartial.setVisibility(View.GONE);
        } else {
            viewBinding.transcriptPartial.setVisibility(View.VISIBLE);
            viewBinding.transcriptPartial.setText(text);
        }
    }

    private void applyTranscript(Transcript newTranscript) {
        if (newTranscript == null || !isAdded()) {
            return;
        }
        transcript = newTranscript;
        media.setTranscript(newTranscript);
        adapter.setMedia(media);
    }

    private void offerModelDownload(TranscriptUpdateEvent event) {
        final ModelCatalog.LanguagePack pack = event.suggestedPackId != null
                ? ModelCatalog.getPack(event.suggestedPackId) : null;
        if (pack == null) {
            Toast.makeText(getContext(), R.string.ai_transcript_needs_model_unknown,
                    Toast.LENGTH_LONG).show();
            if (transcript == null || transcript.getSegmentCount() == 0) {
                dismiss();
            }
            return;
        }
        String message = event.languageCode != null
                ? getString(R.string.ai_transcript_needs_model_message,
                        ModelCatalog.languageDisplayName(event.languageCode))
                : getString(R.string.ai_transcript_needs_model_message, pack.getDisplayName());
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.ai_transcript_needs_model_title)
                .setMessage(message)
                .setPositiveButton(R.string.ai_transcript_download_and_start, (dialog, which) ->
                        downloadPackAndStart(pack))
                .setNegativeButton(R.string.cancel_label, (dialog, which) -> {
                    if (transcript == null || transcript.getSegmentCount() == 0) {
                        dismiss();
                    }
                })
                .show();
    }

    private void downloadPackAndStart(ModelCatalog.LanguagePack pack) {
        if (!isAdded()) {
            return;
        }
        viewBinding.progLoading.setVisibility(View.VISIBLE);
        viewBinding.toolbar.setSubtitle(pack.getDisplayName());
        final android.content.Context context = requireContext();
        if (downloadExecutor.isShutdown()) {
            return;
        }
        downloadExecutor.execute(() -> ModelManager.downloadPack(context, pack.id,
                new ModelManager.DownloadListener() {
                    @Override
                    public void onProgress(int percent, String message) {
                        runOnUiThread(() -> {
                            if (isAdded()) {
                                viewBinding.toolbar.setSubtitle(
                                        message + " " + percent + "%");
                            }
                        });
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
                            if (!isAdded()) {
                                return;
                            }
                            viewBinding.toolbar.setSubtitle(null);
                            if (error != null) {
                                Toast.makeText(getContext(),
                                        getString(R.string.ai_transcription_download_failed,
                                                error.getMessage()), Toast.LENGTH_LONG).show();
                                dismiss();
                            } else {
                                startAiTranscript();
                            }
                        });
                    }
                }));
    }

    private void runOnUiThread(Runnable runnable) {
        View view = getView();
        if (view != null) {
            view.post(runnable);
        }
    }

    public void scrollToPosition(int pos) {
        if (pos <= 0) {
            return;
        }
        if (!viewBinding.followAudioCheckbox.isChecked() && !doInitialScroll) {
            return;
        }
        doInitialScroll = false;

        boolean quickScroll = Math.abs(layoutManager.findFirstVisibleItemPosition() - pos) > 5;
        if (layoutManager.findFirstVisibleItemPosition() < pos - 1
                && !viewBinding.transcriptList.canScrollVertically(1)) {
            return;
        }
        if (quickScroll) {
            viewBinding.transcriptList.scrollToPosition(pos - 1);
            // Additionally, smooth scroll, so that currently active segment is on top of screen
        }
        LinearSmoothScroller smoothScroller = new LinearSmoothScroller(getContext()) {
            @Override
            protected int getVerticalSnapPreference() {
                return LinearSmoothScroller.SNAP_TO_START;
            }

            protected float calculateSpeedPerPixel(DisplayMetrics displayMetrics) {
                return (quickScroll ? 200 : 1000) / (float) displayMetrics.densityDpi;
            }
        };
        smoothScroller.setTargetPosition(pos - 1);
        layoutManager.startSmoothScroll(smoothScroller);
    }

    @Override
    public void onStop() {
        super.onStop();
        if (disposable != null) {
            disposable.dispose();
        }
        EventBus.getDefault().unregister(this);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        downloadExecutor.shutdownNow();
    }

    private boolean onMenuItemClick(MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.action_refresh) {
            viewBinding.progLoading.setVisibility(View.VISIBLE);
            loadMediaInfo(true);
            return true;
        } else if (id == R.id.action_ai_transcript) {
            startAiTranscript();
            return true;
        } else if (id == R.id.action_transcribe_rest) {
            if (media != null && isAdded()) {
                viewBinding.progLoading.setVisibility(View.GONE);
                viewBinding.toolbar.setSubtitle(getString(R.string.ai_transcript_progress, 0));
                TranscriptionEngine.getInstance(requireContext()).transcribeRest(media.getId());
            }
            return true;
        } else if (id == R.id.action_stop_ai_transcript) {
            if (media != null && isAdded()) {
                TranscriptionEngine.getInstance(requireContext()).stop(media.getId());
            }
            return true;
        } else if (id == R.id.action_copy) {
            copySelectedText();
            setMultiselectMode(false);
            return true;
        } else if (id == R.id.action_cancel_copy) {
            setMultiselectMode(false);
            return true;
        } else if (id == R.id.action_select_all) {
            adapter.selectAll();
            return true;
        }
        return false;
    }
}
