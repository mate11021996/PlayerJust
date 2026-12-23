package com.brouken.player;

import static android.content.pm.PackageManager.FEATURE_EXPANDED_PICTURE_IN_PICTURE;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.AppOpsManager;
import android.app.PendingIntent;
import android.app.PictureInPictureParams;
import android.app.RemoteAction;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.UriPermission;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.media.AudioManager;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.LoudnessEnhancer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.Rational;
import android.util.TypedValue;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.accessibility.CaptioningManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.coordinatorlayout.widget.CoordinatorLayout;
import androidx.core.content.ContextCompat;
import androidx.documentfile.provider.DocumentFile;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.Timeline;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlaybackException;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.RenderersFactory;
import androidx.media3.exoplayer.SeekParameters;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory;
import androidx.media3.extractor.ts.TsExtractor;
import androidx.media3.session.MediaSession;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.CaptionStyleCompat;
import androidx.media3.ui.DefaultTimeBar;
import androidx.media3.ui.PlayerControlView;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.SubtitleView;
import androidx.media3.ui.TimeBar;

import com.brouken.player.dtpv.DoubleTapPlayerView;
import com.brouken.player.dtpv.youtube.YouTubeOverlay;
import com.getkeepsafe.taptargetview.TapTarget;
import com.getkeepsafe.taptargetview.TapTargetView;
import com.google.android.material.snackbar.Snackbar;

import java.io.File;
import java.io.OutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

public class PlayerActivity extends Activity {

    private PlayerListener playerListener;
    private BroadcastReceiver mReceiver;
    private AudioManager mAudioManager;
    private MediaSession mediaSession;
    private DefaultTrackSelector trackSelector;
    public static LoudnessEnhancer loudnessEnhancer;

    public CustomPlayerView playerView;
    public static ExoPlayer player;
    private SeekAwareLoadControl catchupSeekLoadControl;
    private SeekAwareLoadControl liveStreamSeekLoadControl;
    private boolean catchupHlsPlayback;
    private LiveStreamDetectionDataSource.State liveStreamDetectionState;
    private boolean liveStreamHasPlayed;
    private boolean liveStreamRecoveryPending;
    private boolean liveStreamRecoveryAttemptStarted;
    private long liveStreamRecoveryAttempts;
    private long liveStreamRecoveryGeneration;
    private long liveHlsSmartRecoveryGeneration;
    private Runnable liveHlsSmartRecoveryRunnable;
    private Runnable liveStreamRecoveryWatchdogRunnable;

    private SeekAwareLoadControl getActiveHlsSeekLoadControl() {
        return catchupSeekLoadControl != null
                ? catchupSeekLoadControl : liveStreamSeekLoadControl;
    }
    private boolean catchupHasPlayed;
    private boolean catchupEdgeFrameHeld;
    private int lastPlaybackState = Player.STATE_IDLE;
    private static final long CATCHUP_EDGE_BUFFER_AHEAD_MS = 8_000L;
    private static final long CATCHUP_STALL_CHECK_INTERVAL_MS = 2_000L;
    private static final long CATCHUP_STALL_TIMEOUT_MS = 12_000L;
    private long catchupLastProgressPositionMs = C.TIME_UNSET;
    private long catchupLastProgressRealtimeMs = C.TIME_UNSET;
    private long catchupRecoveryGeneration;
    private boolean catchupRecoveryPending;
    private Runnable catchupStallWatchdogRunnable;

    // Merge rapid +/-10-second presses and all key-repeat events from a held key
    // into one seek issued after release. The 180ms window still merges separate taps.
    private static final long KEY_SEEK_DEBOUNCE_MS = 180L;
    private static final long CATCHUP_KEY_SEEK_SYNC_TOLERANCE_US = 1_500_000L;
    private boolean keySeekKeyHeld;
    private long pendingKeySeekPosition = C.TIME_UNSET;
    private final Runnable applyPendingKeySeek = () -> {
        if (keySeekKeyHeld) return;
        final long target = pendingKeySeekPosition;
        pendingKeySeekPosition = C.TIME_UNSET;
        if (player != null && target != C.TIME_UNSET) {
            long before = player.getCurrentPosition();
            SeekParameters seekParameters = catchupHlsPlayback
                    ? new SeekParameters(CATCHUP_KEY_SEEK_SYNC_TOLERANCE_US,
                            CATCHUP_KEY_SEEK_SYNC_TOLERANCE_US)
                    : SeekParameters.EXACT;
            String seekMode = catchupHlsPlayback
                    ? "BOUNDED_CLOSEST_SYNC_1500MS" : "EXACT";
            HlsDiagnostics.log("SEEK_APPLIED targetMs=" + target + " beforeMs=" + before
                    + " deltaMs=" + (target - before) + " parameters=" + seekMode);
            SeekAwareLoadControl activeSeekLoadControl = getActiveHlsSeekLoadControl();
            if (activeSeekLoadControl != null) {
                activeSeekLoadControl.onSeekRequested(target);
            }
            player.setSeekParameters(seekParameters);
            player.seekTo(target);
        }
    };
    private YouTubeOverlay youTubeOverlay;

    private Object mPictureInPictureParamsBuilder;

    public Prefs mPrefs;
    public BrightnessControl mBrightnessControl;
    public static boolean haveMedia;
    private boolean videoLoading;
    // Counts automatic catch-up source recoveries; reset only when a new item is initialized.
    private long catchupRecoveryAttempts = 0;
    public static boolean controllerVisible;
    public static boolean controllerVisibleFully;
    public static Snackbar snackbar;
    private ExoPlaybackException errorToShow;
    public static int boostLevel = 0;
    private boolean isScaling = false;
    private boolean isScaleStarting = false;
    private float scaleFactor = 1.0f;

    private static final int REQUEST_CHOOSER_VIDEO = 1;
    private static final int REQUEST_CHOOSER_SUBTITLE = 2;
    private static final int REQUEST_CHOOSER_SCOPE_DIR = 10;
    private static final int REQUEST_CHOOSER_VIDEO_MEDIASTORE = 20;
    private static final int REQUEST_CHOOSER_SUBTITLE_MEDIASTORE = 21;
    private static final int REQUEST_SETTINGS = 100;
    private static final int REQUEST_HLS_DIAGNOSTICS = 301;
    private static final int REQUEST_SYSTEM_CAPTIONS = 200;
    public static final int CONTROLLER_TIMEOUT = 3500;
    private static final String ACTION_MEDIA_CONTROL = "media_control";
    private static final String EXTRA_CONTROL_TYPE = "control_type";
    private static final int REQUEST_PLAY = 1;
    private static final int REQUEST_PAUSE = 2;
    private static final int CONTROL_TYPE_PLAY = 1;
    private static final int CONTROL_TYPE_PAUSE = 2;

    private CoordinatorLayout coordinatorLayout;
    private TextView titleView;
    private ImageButton buttonOpen;
    private ImageButton buttonPiP;
    private ImageButton buttonAspectRatio;
    private ImageButton buttonRotation;
    private ImageButton exoSettings;
    private ImageButton exoPlayPause;
    private ProgressBar loadingProgressBar;
    private PlayerControlView controlView;
    private CustomDefaultTimeBar timeBar;

    private boolean restoreOrientationLock;
    private boolean restorePlayState;
    private boolean restorePlayStateAllowed;
    private boolean play;
    private float subtitlesScale;
    private boolean isScrubbing;
    private boolean scrubbingNoticeable;
    private long scrubbingStart;
    public boolean frameRendered;
    private boolean alive;
    public static boolean focusPlay = false;
    private Uri nextUri;
    private static boolean isTvBox;
    public static boolean locked = false;
    private Thread nextUriThread;
    public Thread frameRateSwitchThread;

    public static boolean restoreControllerTimeout = false;
    public static boolean shortControllerTimeout = false;

    final Rational rationalLimitWide = new Rational(239, 100);
    final Rational rationalLimitTall = new Rational(100, 239);

    static final String API_POSITION = "position";
    static final String API_DURATION = "duration";
    static final String API_RETURN_RESULT = "return_result";
    static final String API_SUBS = "subs";
    static final String API_SUBS_ENABLE = "subs.enable";
    static final String API_SUBS_NAME = "subs.name";
    static final String API_TITLE = "title";
    static final String API_END_BY = "end_by";
    boolean apiAccess;
    boolean apiAccessPartial;
    String apiTitle;
    List<MediaItem.SubtitleConfiguration> apiSubs = new ArrayList<>();
    boolean intentReturnResult;
    boolean playbackFinished;

    DisplayManager displayManager;
    DisplayManager.DisplayListener displayListener;
    SubtitleFinder subtitleFinder;

    Runnable barsHider = () -> {
        if (playerView != null && !controllerVisible) {
            Utils.toggleSystemUi(PlayerActivity.this, playerView, false);
        }
    };

    @RequiresApi(api = Build.VERSION_CODES.O)
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        HlsDiagnostics.initialize(this);
        // Rotate ASAP, before super/inflating to avoid glitches with activity launch animation
        mPrefs = new Prefs(this);
        Utils.setOrientation(this, mPrefs.orientation);

        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT == 28 && Build.MANUFACTURER.equalsIgnoreCase("xiaomi") &&
                (Build.DEVICE.equalsIgnoreCase("oneday") || Build.DEVICE.equalsIgnoreCase("once"))) {
            setContentView(R.layout.activity_player_textureview);
        } else {
            setContentView(R.layout.activity_player);
        }

        if (Build.VERSION.SDK_INT >= 31) {
            Window window = getWindow();
            if (window != null) {
                window.setDecorFitsSystemWindows(false);
                WindowInsetsController windowInsetsController = window.getInsetsController();
                if (windowInsetsController != null) {
                    // On Android 12 BEHAVIOR_DEFAULT allows system gestures without visible system bars
                    windowInsetsController.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_DEFAULT);
                }
            }
        }

        isTvBox = Utils.isTvBox(this);

        if (isTvBox) {
            AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES);
        }

        final Intent launchIntent = getIntent();
        final String action = launchIntent.getAction();
        final String type = launchIntent.getType();

        if ("com.brouken.player.action.SHORTCUT_VIDEOS".equals(action)) {
            openFile(Utils.getMoviesFolderUri());
        } else if (Intent.ACTION_SEND.equals(action) && "text/plain".equals(type)) {
            String text = launchIntent.getStringExtra(Intent.EXTRA_TEXT);
            if (text != null) {
                final Uri parsedUri = Uri.parse(text);
                if (parsedUri.isAbsolute()) {
                    mPrefs.updateMedia(this, parsedUri, null);
                    focusPlay = true;
                }
            }
        } else if (launchIntent.getData() != null) {
            resetApiAccess();
            final Uri uri = launchIntent.getData();
            if (SubtitleUtils.isSubtitle(uri, type)) {
                handleSubtitles(uri);
            } else {
                Bundle bundle = launchIntent.getExtras();
                if (bundle != null) {
                    apiAccess = bundle.containsKey(API_POSITION) || bundle.containsKey(API_RETURN_RESULT)
                            || bundle.containsKey(API_SUBS) || bundle.containsKey(API_SUBS_ENABLE);
                    if (apiAccess) {
                        mPrefs.setPersistent(false);
                    } else if (bundle.containsKey(API_TITLE)) {
                        apiAccessPartial = true;
                    }
                    apiTitle = bundle.getString(API_TITLE);
                }

                mPrefs.updateMedia(this, uri, type);

                if (bundle != null) {
                    Uri defaultSub = null;
                    Parcelable[] subsEnable = bundle.getParcelableArray(API_SUBS_ENABLE);
                    if (subsEnable != null && subsEnable.length > 0) {
                        defaultSub = (Uri) subsEnable[0];
                    }

                    Parcelable[] subs = bundle.getParcelableArray(API_SUBS);
                    String[] subsName = bundle.getStringArray(API_SUBS_NAME);
                    if (subs != null && subs.length > 0) {
                        for (int i = 0; i < subs.length; i++) {
                            Uri sub = (Uri) subs[i];
                            String name = null;
                            if (subsName != null && subsName.length > i) {
                                name = subsName[i];
                            }
                            apiSubs.add(SubtitleUtils.buildSubtitle(this, sub, name, sub.equals(defaultSub)));
                        }
                    }
                }

                if (apiSubs.isEmpty()) {
                    searchSubtitles();
                }

                if (bundle != null) {
                    intentReturnResult = bundle.getBoolean(API_RETURN_RESULT);

                    if (bundle.containsKey(API_POSITION)) {
                        mPrefs.updatePosition((long) bundle.getInt(API_POSITION));
                    }
                }
            }
            focusPlay = true;
        }

        coordinatorLayout = findViewById(R.id.coordinatorLayout);
        mAudioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        playerView = findViewById(R.id.video_view);
        exoPlayPause = findViewById(R.id.exo_play_pause);
        loadingProgressBar = findViewById(R.id.loading);

        playerView.setShowNextButton(false);
        playerView.setShowPreviousButton(false);
        playerView.setShowFastForwardButton(false);
        playerView.setShowRewindButton(false);

        playerView.setRepeatToggleModes(Player.REPEAT_MODE_ONE);

        playerView.setControllerHideOnTouch(false);
        playerView.setControllerAutoShow(true);

        ((DoubleTapPlayerView)playerView).setDoubleTapEnabled(false);

        timeBar = playerView.findViewById(R.id.exo_progress);
        timeBar.addListener(new TimeBar.OnScrubListener() {
            @Override
            public void onScrubStart(TimeBar timeBar, long position) {
                if (player == null) {
                    return;
                }
                restorePlayState = player.isPlaying();
                if (restorePlayState) {
                    player.pause();
                }
                scrubbingNoticeable = false;
                isScrubbing = true;
                frameRendered = true;
                playerView.setControllerShowTimeoutMs(-1);
                scrubbingStart = player.getCurrentPosition();
                player.setSeekParameters(SeekParameters.CLOSEST_SYNC);
                reportScrubbing(position);
            }

            @Override
            public void onScrubMove(TimeBar timeBar, long position) {
                reportScrubbing(position);
            }

            @Override
            public void onScrubStop(TimeBar timeBar, long position, boolean canceled) {
                playerView.setCustomErrorMessage(null);
                isScrubbing = false;
                if (restorePlayState) {
                    restorePlayState = false;
                    playerView.setControllerShowTimeoutMs(PlayerActivity.CONTROLLER_TIMEOUT);
                    if (player != null) {
                        player.setPlayWhenReady(true);
                    }
                }
            }
        });

        buttonOpen = new ImageButton(this, null, 0, R.style.ExoStyledControls_Button_Bottom);
        buttonOpen.setImageResource(R.drawable.ic_folder_open_24dp);
        buttonOpen.setId(View.generateViewId());
        buttonOpen.setContentDescription(getString(R.string.button_open));

        buttonOpen.setOnClickListener(view -> openFile(mPrefs.mediaUri));

        buttonOpen.setOnLongClickListener(view -> {
            if (!isTvBox && mPrefs.askScope) {
                askForScope(true, false);
            } else {
                loadSubtitleFile(mPrefs.mediaUri);
            }
            return true;
        });

        if (Utils.isPiPSupported(this)) {
            // TODO: Android 12 improvements:
            // https://developer.android.com/about/versions/12/features/pip-improvements
            mPictureInPictureParamsBuilder = new PictureInPictureParams.Builder();
            boolean success = updatePictureInPictureActions(R.drawable.ic_play_arrow_24dp, R.string.exo_controls_play_description, CONTROL_TYPE_PLAY, REQUEST_PLAY);

            if (success) {
                buttonPiP = new ImageButton(this, null, 0, R.style.ExoStyledControls_Button_Bottom);
                buttonPiP.setContentDescription(getString(R.string.button_pip));
                buttonPiP.setImageResource(R.drawable.ic_picture_in_picture_alt_24dp);

                buttonPiP.setOnClickListener(view -> enterPiP());
            }
        }

        buttonAspectRatio = new ImageButton(this, null, 0, R.style.ExoStyledControls_Button_Bottom);
        buttonAspectRatio.setId(Integer.MAX_VALUE - 100);
        buttonAspectRatio.setContentDescription(getString(R.string.button_crop));
        updatebuttonAspectRatioIcon();
        buttonAspectRatio.setOnClickListener(view -> {
            playerView.setScale(1.f);
            if (playerView.getResizeMode() == AspectRatioFrameLayout.RESIZE_MODE_FIT) {
                playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_ZOOM);
                Utils.showText(playerView, getString(R.string.video_resize_crop));
            } else {
                // Default mode
                playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
                Utils.showText(playerView, getString(R.string.video_resize_fit));
            }
            updatebuttonAspectRatioIcon();
            resetHideCallbacks();
        });
        if (isTvBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            buttonAspectRatio.setOnLongClickListener(v -> {
                scaleStart();
                updatebuttonAspectRatioIcon();
                return true;
            });
        }
        buttonRotation = new ImageButton(this, null, 0, R.style.ExoStyledControls_Button_Bottom);
        buttonRotation.setContentDescription(getString(R.string.button_rotate));
        updateButtonRotation();
        buttonRotation.setOnClickListener(view -> {
            mPrefs.orientation = Utils.getNextOrientation(mPrefs.orientation);
            Utils.setOrientation(PlayerActivity.this, mPrefs.orientation);
            updateButtonRotation();
            Utils.showText(playerView, getString(mPrefs.orientation.description), 2500);
            resetHideCallbacks();
        });

        final int titleViewPaddingHorizontal = Utils.dpToPx(14);
        final int titleViewPaddingVertical = getResources().getDimensionPixelOffset(R.dimen.exo_styled_bottom_bar_time_padding);
        FrameLayout centerView = playerView.findViewById(R.id.exo_controls_background);
        titleView = new TextView(this);
        titleView.setBackgroundResource(R.color.ui_controls_background);
        titleView.setTextColor(Color.WHITE);
        titleView.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        titleView.setPadding(titleViewPaddingHorizontal, titleViewPaddingVertical, titleViewPaddingHorizontal, titleViewPaddingVertical);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        titleView.setVisibility(View.GONE);
        titleView.setMaxLines(1);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setTextDirection(View.TEXT_DIRECTION_LOCALE);
        centerView.addView(titleView);

        titleView.setOnLongClickListener(view -> {
            // Prevent FileUriExposedException
            if (mPrefs.mediaUri != null && ContentResolver.SCHEME_FILE.equals(mPrefs.mediaUri.getScheme())) {
                return false;
            }

            final Intent shareIntent = new Intent(Intent.ACTION_SEND);
            shareIntent.putExtra(Intent.EXTRA_STREAM, mPrefs.mediaUri);
            if (mPrefs.mediaType == null)
                shareIntent.setType("video/*");
            else
                shareIntent.setType(mPrefs.mediaType);
            shareIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            // Start without intent chooser to allow any target to be set as default
            startActivity(shareIntent);

            return true;
        });

        controlView = playerView.findViewById(R.id.exo_controller);
        controlView.setOnApplyWindowInsetsListener((view, windowInsets) -> {
            if (windowInsets != null) {
                if (Build.VERSION.SDK_INT >= 31) {
                    boolean visibleBars = windowInsets.isVisible(WindowInsets.Type.statusBars());
                    if (visibleBars && !controllerVisible) {
                        playerView.postDelayed(barsHider, 2500);
                    } else {
                        playerView.removeCallbacks(barsHider);
                    }
                }

                view.setPadding(0, windowInsets.getSystemWindowInsetTop(),
                        0, windowInsets.getSystemWindowInsetBottom());

                int insetLeft = windowInsets.getSystemWindowInsetLeft();
                int insetRight = windowInsets.getSystemWindowInsetRight();

                int paddingLeft = 0;
                int marginLeft = insetLeft;

                int paddingRight = 0;
                int marginRight = insetRight;

                if (Build.VERSION.SDK_INT >= 28 && windowInsets.getDisplayCutout() != null) {
                    if (windowInsets.getDisplayCutout().getSafeInsetLeft() == insetLeft) {
                        paddingLeft = insetLeft;
                        marginLeft = 0;
                    }
                    if (windowInsets.getDisplayCutout().getSafeInsetRight() == insetRight) {
                        paddingRight = insetRight;
                        marginRight = 0;
                    }
                }

                Utils.setViewParams(titleView, paddingLeft + titleViewPaddingHorizontal, titleViewPaddingVertical, paddingRight + titleViewPaddingHorizontal, titleViewPaddingVertical,
                        marginLeft, windowInsets.getSystemWindowInsetTop(), marginRight, 0);

                Utils.setViewParams(findViewById(R.id.exo_bottom_bar), paddingLeft, 0, paddingRight, 0,
                        marginLeft, 0, marginRight, 0);

                findViewById(R.id.exo_progress).setPadding(windowInsets.getSystemWindowInsetLeft(), 0,
                        windowInsets.getSystemWindowInsetRight(), 0);

                Utils.setViewMargins(findViewById(R.id.exo_error_message), 0, windowInsets.getSystemWindowInsetTop() / 2, 0, getResources().getDimensionPixelSize(R.dimen.exo_error_message_margin_bottom) + windowInsets.getSystemWindowInsetBottom() / 2);

                windowInsets.consumeSystemWindowInsets();
            }
            return windowInsets;
        });
        timeBar.setAdMarkerColor(Color.argb(0x00, 0xFF, 0xFF, 0xFF));
        timeBar.setPlayedAdMarkerColor(Color.argb(0x98, 0xFF, 0xFF, 0xFF));

        try {
            CustomDefaultTrackNameProvider customDefaultTrackNameProvider = new CustomDefaultTrackNameProvider(getResources());
            final Field field = PlayerControlView.class.getDeclaredField("trackNameProvider");
            field.setAccessible(true);
            field.set(controlView, customDefaultTrackNameProvider);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            e.printStackTrace();
        }

        findViewById(R.id.delete).setOnClickListener(view -> askDeleteMedia());

        findViewById(R.id.next).setOnClickListener(view -> {
            if (!isTvBox && mPrefs.askScope) {
                askForScope(false, true);
            } else {
                skipToNext();
            }
        });

        exoPlayPause.setOnClickListener(view -> dispatchPlayPause());

        // Prevent double tap actions in controller
        findViewById(R.id.exo_bottom_bar).setOnTouchListener((v, event) -> true);
        //titleView.setOnTouchListener((v, event) -> true);

        playerListener = new PlayerListener();

        mBrightnessControl = new BrightnessControl(this);
        if (mPrefs.brightness >= 0) {
            mBrightnessControl.currentBrightnessLevel = mPrefs.brightness;
            mBrightnessControl.setScreenBrightness(mBrightnessControl.levelToBrightness(mBrightnessControl.currentBrightnessLevel));
        }
        playerView.setBrightnessControl(mBrightnessControl);

        final LinearLayout exoBasicControls = playerView.findViewById(R.id.exo_basic_controls);
        final ImageButton exoSubtitle = exoBasicControls.findViewById(R.id.exo_subtitle);
        exoBasicControls.removeView(exoSubtitle);

        exoSettings = exoBasicControls.findViewById(R.id.exo_settings);
        exoBasicControls.removeView(exoSettings);
        final ImageButton exoRepeat = exoBasicControls.findViewById(R.id.exo_repeat_toggle);
        exoBasicControls.removeView(exoRepeat);
        //exoBasicControls.setVisibility(View.GONE);

        exoSettings.setOnLongClickListener(view -> {
            new AlertDialog.Builder(this)
                    .setTitle("PlayerJust test tools")
                    .setItems(new String[] { "Settings", "Export HLS diagnostics" },
                            (dialog, which) -> {
                                if (which == 0) {
                                    Intent intent = new Intent(this, SettingsActivity.class);
                                    startActivityForResult(intent, REQUEST_SETTINGS);
                                } else {
                                    Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                                    intent.setType("text/plain");
                                    intent.putExtra(Intent.EXTRA_TITLE, "PlayerJust-HLS-diagnostics.txt");
                                    startActivityForResult(intent, REQUEST_HLS_DIAGNOSTICS);
                                }
                            }).show();
            return true;
        });

        exoSubtitle.setOnLongClickListener(v -> {
            enableRotation();
            safelyStartActivityForResult(new Intent(Settings.ACTION_CAPTIONING_SETTINGS), REQUEST_SYSTEM_CAPTIONS);
            return true;
        });

        updateButtons(false);

        final HorizontalScrollView horizontalScrollView = (HorizontalScrollView) getLayoutInflater().inflate(R.layout.controls, null);
        final LinearLayout controls = horizontalScrollView.findViewById(R.id.controls);

        controls.addView(buttonOpen);
        controls.addView(exoSubtitle);
        controls.addView(buttonAspectRatio);
        if (Utils.isPiPSupported(this) && buttonPiP != null) {
            controls.addView(buttonPiP);
        }
        if (mPrefs.repeatToggle) {
            controls.addView(exoRepeat);
        }
        if (!isTvBox) {
            controls.addView(buttonRotation);
        }
        controls.addView(exoSettings);

        exoBasicControls.addView(horizontalScrollView);

        if (Build.VERSION.SDK_INT > 23) {
            horizontalScrollView.setOnScrollChangeListener((view, i, i1, i2, i3) -> resetHideCallbacks());
        }

        playerView.setControllerVisibilityListener(new PlayerView.ControllerVisibilityListener() {
            @Override
            public void onVisibilityChanged(int visibility) {
                controllerVisible = visibility == View.VISIBLE;
                controllerVisibleFully = playerView.isControllerFullyVisible();

                if (PlayerActivity.restoreControllerTimeout) {
                    restoreControllerTimeout = false;
                    if (player == null || !player.isPlaying()) {
                        playerView.setControllerShowTimeoutMs(-1);
                    } else {
                        playerView.setControllerShowTimeoutMs(PlayerActivity.CONTROLLER_TIMEOUT);
                    }
                }

                // https://developer.android.com/training/system-ui/immersive
                Utils.toggleSystemUi(PlayerActivity.this, playerView, visibility == View.VISIBLE);
                if (visibility == View.VISIBLE) {
                    // Because when using dpad controls, focus resets to first item in bottom controls bar
                    findViewById(R.id.exo_play_pause).requestFocus();
                }

                if (controllerVisible && playerView.isControllerFullyVisible()) {
                    if (mPrefs.firstRun) {
                        TapTargetView.showFor(PlayerActivity.this,
                                TapTarget.forView(buttonOpen, getString(R.string.onboarding_open_title), getString(R.string.onboarding_open_description))
                                        .outerCircleColor(R.color.green)
                                        .targetCircleColor(R.color.white)
                                        .titleTextSize(22)
                                        .titleTextColor(R.color.white)
                                        .descriptionTextSize(14)
                                        .cancelable(true),
                                new TapTargetView.Listener() {
                                    @Override
                                    public void onTargetClick(TapTargetView view) {
                                        super.onTargetClick(view);
                                        buttonOpen.performClick();
                                    }
                                });
                        // TODO: Explain gestures?
                        //  "Use vertical and horizontal gestures to change brightness, volume and seek in video"
                        mPrefs.markFirstRun();
                    }
                    if (errorToShow != null) {
                        showError(errorToShow);
                        errorToShow = null;
                    }
                }
            }
        });

        youTubeOverlay = findViewById(R.id.youtube_overlay);
        youTubeOverlay.performListener(new YouTubeOverlay.PerformListener() {
            @Override
            public void onAnimationStart() {
                youTubeOverlay.setAlpha(1.0f);
                youTubeOverlay.setVisibility(View.VISIBLE);
            }

            @Override
            public void onAnimationEnd() {
                youTubeOverlay.animate()
                        .alpha(0.0f)
                        .setDuration(300)
                        .setListener(new AnimatorListenerAdapter() {
                            @Override
                            public void onAnimationEnd(Animator animation) {
                                youTubeOverlay.setVisibility(View.GONE);
                                youTubeOverlay.setAlpha(1.0f);
                            }
                        });
            }
        });

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (useMediaStore()) {
                Utils.scanMediaStorage(this);
            }
        }
    }

    @Override
    public void onStart() {
        super.onStart();
        alive = true;
        if (!(isTvBox && Build.VERSION.SDK_INT >= 31)) {
            updateSubtitleStyle(this);
        }
        if (Build.VERSION.SDK_INT >= 31) {
            playerView.removeCallbacks(barsHider);
            Utils.toggleSystemUi(this, playerView, true);
        }
        initializePlayer();
        updateButtonRotation();
    }

    @Override
    public void onResume() {
        super.onResume();
        restorePlayStateAllowed = true;
        if (isTvBox && Build.VERSION.SDK_INT >= 31) {
            updateSubtitleStyle(this);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        savePlayer();
    }

    @Override
    public void onStop() {
        super.onStop();
        alive = false;
        if (Build.VERSION.SDK_INT >= 31) {
            playerView.removeCallbacks(barsHider);
        }
        playerView.setCustomErrorMessage(null);
        playerView.removeCallbacks(applyPendingKeySeek);
        pendingKeySeekPosition = C.TIME_UNSET;
        releasePlayer(false);
    }

    @Override
    public void onBackPressed() {
        restorePlayStateAllowed = false;
        super.onBackPressed();
    }

    @Override
    public void finish() {
        if (intentReturnResult) {
            Intent intent = new Intent("com.mxtech.intent.result.VIEW");
            intent.putExtra(API_END_BY, playbackFinished ? "playback_completion" : "user");
            if (!playbackFinished) {
                if (player != null) {
                    long duration = player.getDuration();
                    if (duration != C.TIME_UNSET) {
                        intent.putExtra(API_DURATION, (int) player.getDuration());
                    }
                    if (player.isCurrentMediaItemSeekable()) {
                        if (mPrefs.persistentMode) {
                            intent.putExtra(API_POSITION, (int) mPrefs.nonPersitentPosition);
                        } else {
                            intent.putExtra(API_POSITION, (int) player.getCurrentPosition());
                        }
                    }
                }
            }
            setResult(Activity.RESULT_OK, intent);
        }

        super.finish();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);

        if (intent != null) {
            final String action = intent.getAction();
            final String type = intent.getType();
            final Uri uri = intent.getData();

            if (Intent.ACTION_VIEW.equals(action) && uri != null) {
                if (SubtitleUtils.isSubtitle(uri, type)) {
                    handleSubtitles(uri);
                } else {
                    mPrefs.updateMedia(this, uri, type);
                    searchSubtitles();
                }
                focusPlay = true;
                initializePlayer();
            } else if (Intent.ACTION_SEND.equals(action) && "text/plain".equals(type)) {
                String text = intent.getStringExtra(Intent.EXTRA_TEXT);
                if (text != null) {
                    final Uri parsedUri = Uri.parse(text);
                    if (parsedUri.isAbsolute()) {
                        mPrefs.updateMedia(this, parsedUri, null);
                        focusPlay = true;
                        initializePlayer();
                    }
                }
            }
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_BUTTON_SELECT:
                if (player == null)
                    break;
                if (keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE) {
                    player.pause();
                } else if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY) {
                    player.play();
                } else if (player.isPlaying()) {
                    player.pause();
                } else {
                    player.play();
                }
                return true;
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
                Utils.adjustVolume(this, mAudioManager, playerView, keyCode == KeyEvent.KEYCODE_VOLUME_UP, event.getRepeatCount() == 0, true);
                return true;
            case KeyEvent.KEYCODE_BUTTON_START:
            case KeyEvent.KEYCODE_BUTTON_A:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_SPACE:
                if (player == null)
                    break;
                if (!controllerVisibleFully) {
                    if (player.isPlaying()) {
                        player.pause();
                    } else {
                        player.play();
                    }
                    return true;
                }
                break;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_BUTTON_L2:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                if (!controllerVisibleFully || keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) {
                    if (player == null)
                        break;
                    playerView.removeCallbacks(playerView.textClearRunnable);
                    keySeekKeyHeld = true;
                    playerView.removeCallbacks(applyPendingKeySeek);
                    long pos = pendingKeySeekPosition != C.TIME_UNSET
                            ? pendingKeySeekPosition : player.getCurrentPosition();
                    if (playerView.keySeekStart == -1) {
                        playerView.keySeekStart = pos;
                    }
                    // Keep the existing 10-second step; combine rapid presses before seeking.
                    long seekTo = Math.max(0L, pos - 10_000L);
                    HlsDiagnostics.log("SEEK_QUEUED direction=BACK targetMs=" + seekTo
                            + " currentMs=" + player.getCurrentPosition());
                    pendingKeySeekPosition = seekTo;
                    final String message = Utils.formatMilisSign(seekTo - playerView.keySeekStart) + "\n" + Utils.formatMilis(seekTo);
                    playerView.setCustomErrorMessage(message);
                    return true;
                }
                break;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_BUTTON_R2:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                if (!controllerVisibleFully || keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) {
                    if (player == null)
                        break;
                    playerView.removeCallbacks(playerView.textClearRunnable);
                    keySeekKeyHeld = true;
                    playerView.removeCallbacks(applyPendingKeySeek);
                    long pos = pendingKeySeekPosition != C.TIME_UNSET
                            ? pendingKeySeekPosition : player.getCurrentPosition();
                    if (playerView.keySeekStart == -1) {
                        playerView.keySeekStart = pos;
                    }
                    // Keep the existing 10-second step; combine rapid presses before seeking.
                    long seekTo = pos + 10_000L;
                    long seekMax = player.getDuration();
                    if (seekMax != C.TIME_UNSET && seekTo > seekMax)
                        seekTo = seekMax;
                    HlsDiagnostics.log("SEEK_QUEUED direction=FORWARD targetMs=" + seekTo
                            + " currentMs=" + player.getCurrentPosition());
                    pendingKeySeekPosition = seekTo;
                    final String message = Utils.formatMilisSign(seekTo - playerView.keySeekStart) + "\n" + Utils.formatMilis(seekTo);
                    playerView.setCustomErrorMessage(message);
                    return true;
                }
                break;
            case KeyEvent.KEYCODE_BACK:
                if (isTvBox) {
                    if (controllerVisible && player != null && player.isPlaying()) {
                        playerView.hideController();
                        return true;
                    } else {
                        onBackPressed();
                    }
                }
                break;
            case KeyEvent.KEYCODE_UNKNOWN:
                return super.onKeyDown(keyCode, event);
            default:
                if (!controllerVisibleFully) {
                    playerView.showController();
                    return true;
                }
                break;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
                playerView.postDelayed(playerView.textClearRunnable, CustomPlayerView.MESSAGE_TIMEOUT_KEY);
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_BUTTON_L2:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_BUTTON_R2:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                keySeekKeyHeld = false;
                if (pendingKeySeekPosition != C.TIME_UNSET) {
                    playerView.removeCallbacks(applyPendingKeySeek);
                    playerView.postDelayed(applyPendingKeySeek, KEY_SEEK_DEBOUNCE_MS);
                }
                if (!isScrubbing) {
                    playerView.postDelayed(playerView.textClearRunnable, 1000);
                }
                break;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (isScaling) {
            final int keyCode = event.getKeyCode();
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                switch (keyCode) {
                    case KeyEvent.KEYCODE_DPAD_UP:
                        scale(true);
                        break;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        scale(false);
                        break;
                }
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                switch (keyCode) {
                    case KeyEvent.KEYCODE_DPAD_UP:
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        break;
                    default:
                        if (isScaleStarting) {
                            isScaleStarting = false;
                        } else {
                            scaleEnd();
                        }
                }
            }
            return true;
        }

        if (isTvBox && !controllerVisibleFully) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                onKeyDown(event.getKeyCode(), event);
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                onKeyUp(event.getKeyCode(), event);
            }
            return true;
        } else {
            return super.dispatchKeyEvent(event);
        }
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (0 != (event.getSource() & InputDevice.SOURCE_CLASS_POINTER)) {
            switch (event.getAction()) {
                case MotionEvent.ACTION_SCROLL:
                    final float value = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
                    Utils.adjustVolume(this, mAudioManager, playerView, value > 0.0f, Math.abs(value) > 1.0f, true);
                    return true;
            }
        } else if ((event.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK &&
                event.getAction() == MotionEvent.ACTION_MOVE) {
            // TODO: This somehow works, but it would use better filtering
            float value = event.getAxisValue(MotionEvent.AXIS_RZ);
            for (int i = 0; i < event.getHistorySize(); i++) {
                float historical = event.getHistoricalAxisValue(MotionEvent.AXIS_RZ, i);
                if (Math.abs(historical) > value) {
                    value = historical;
                }
            }
            if (Math.abs(value) == 1.0f) {
                Utils.adjustVolume(this, mAudioManager, playerView, value < 0, true, true);
            }
        }
        return super.onGenericMotionEvent(event);
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode, Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig);

        if (isInPictureInPictureMode) {
            // On Android TV it is required to hide controller in this PIP change callback
            playerView.hideController();
            setSubtitleTextSizePiP();
            playerView.setScale(1.f);
            mReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null || !ACTION_MEDIA_CONTROL.equals(intent.getAction()) || player == null) {
                        return;
                    }

                    switch (intent.getIntExtra(EXTRA_CONTROL_TYPE, 0)) {
                        case CONTROL_TYPE_PLAY:
                            player.play();
                            break;
                        case CONTROL_TYPE_PAUSE:
                            player.pause();
                            break;
                    }
                }
            };
            ContextCompat.registerReceiver(this, mReceiver, new IntentFilter(ACTION_MEDIA_CONTROL), ContextCompat.RECEIVER_EXPORTED);
        } else {
            setSubtitleTextSize();
            if (mPrefs.resizeMode == AspectRatioFrameLayout.RESIZE_MODE_ZOOM) {
                playerView.setScale(mPrefs.scale);
            }
            if (mReceiver != null) {
                unregisterReceiver(mReceiver);
                mReceiver = null;
            }
            playerView.setControllerAutoShow(true);
            if (player != null) {
                if (player.isPlaying())
                    Utils.toggleSystemUi(this, playerView, false);
                else
                    playerView.showController();
            }
        }
    }

    void resetApiAccess() {
        apiAccess = false;
        apiAccessPartial = false;
        apiTitle = null;
        apiSubs.clear();
        mPrefs.setPersistent(true);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        try {
            if (restoreOrientationLock) {
                Settings.System.putInt(getContentResolver(), Settings.System.ACCELEROMETER_ROTATION, 0);
                restoreOrientationLock = false;
            }
        } catch (Exception e) {
            e.printStackTrace();
        }

        if (resultCode == RESULT_OK && alive && requestCode != REQUEST_HLS_DIAGNOSTICS) {
            releasePlayer();
        }

        if (requestCode == REQUEST_CHOOSER_VIDEO || requestCode == REQUEST_CHOOSER_VIDEO_MEDIASTORE) {
            if (resultCode == RESULT_OK) {
                resetApiAccess();
                restorePlayState = false;

                final Uri uri = data.getData();

                if (requestCode == REQUEST_CHOOSER_VIDEO) {
                    boolean uriAlreadyTaken = false;

                    // https://commonsware.com/blog/2020/06/13/count-your-saf-uri-permission-grants.html
                    final ContentResolver contentResolver = getContentResolver();
                    for (UriPermission persistedUri : contentResolver.getPersistedUriPermissions()) {
                        if (persistedUri.getUri().equals(mPrefs.scopeUri)) {
                            continue;
                        } else if (persistedUri.getUri().equals(uri)) {
                            uriAlreadyTaken = true;
                        } else {
                            try {
                                contentResolver.releasePersistableUriPermission(persistedUri.getUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            } catch (SecurityException e) {
                                e.printStackTrace();
                            }
                        }
                    }

                    if (!uriAlreadyTaken && uri != null) {
                        try {
                            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        } catch (SecurityException e) {
                            e.printStackTrace();
                        }
                    }
                }

                mPrefs.setPersistent(true);
                mPrefs.updateMedia(this, uri, data.getType());

                if (requestCode == REQUEST_CHOOSER_VIDEO) {
                    searchSubtitles();
                }
            }
        } else if (requestCode == REQUEST_CHOOSER_SUBTITLE || requestCode == REQUEST_CHOOSER_SUBTITLE_MEDIASTORE) {
            if (resultCode == RESULT_OK) {
                Uri uri = data.getData();

                if (requestCode == REQUEST_CHOOSER_SUBTITLE) {
                    try {
                        getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (SecurityException e) {
                        e.printStackTrace();
                    }
                }

                handleSubtitles(uri);
            }
        } else if (requestCode == REQUEST_CHOOSER_SCOPE_DIR) {
            if (resultCode == RESULT_OK) {
                final Uri uri = data.getData();
                try {
                    getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    mPrefs.updateScope(uri);
                    mPrefs.markScopeAsked();
                    searchSubtitles();
                } catch (SecurityException e) {
                    e.printStackTrace();
                }
            }
        } else if (requestCode == REQUEST_HLS_DIAGNOSTICS) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                try {
                    File source = HlsDiagnostics.getLogFile();
                    if (source == null || !source.exists()) {
                        Toast.makeText(this, "No HLS diagnostic log yet", Toast.LENGTH_LONG).show();
                    } else {
                        try (java.io.FileInputStream input = new java.io.FileInputStream(source);
                             OutputStream output = getContentResolver().openOutputStream(data.getData())) {
                            if (output == null) throw new IOException("Cannot open selected destination");
                            byte[] buffer = new byte[8192];
                            int count;
                            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                        }
                        Toast.makeText(this, "HLS diagnostics exported", Toast.LENGTH_LONG).show();
                    }
                } catch (IOException error) {
                    Toast.makeText(this, "Export failed: " + error.getMessage(), Toast.LENGTH_LONG).show();
                }
            }
        } else if (requestCode == REQUEST_SETTINGS) {
            mPrefs.loadUserPreferences();
            updateSubtitleStyle(this);
        } else {
            super.onActivityResult(requestCode, resultCode, data);
        }

        // Init here because onStart won't follow when app was only paused when file chooser was shown
        // (for example pop-up file chooser on tablets)
        if (resultCode == RESULT_OK && alive && requestCode != REQUEST_HLS_DIAGNOSTICS) {
            initializePlayer();
        }
    }

    private void handleSubtitles(Uri uri) {
        // Convert subtitles to UTF-8 if necessary
        SubtitleUtils.clearCache(this);
        uri = Utils.convertToUTF(this, uri);
        mPrefs.updateSubtitle(uri);
    }

    public void initializePlayer() {
        stopCatchupStallWatchdog();
        catchupRecoveryGeneration++;
        catchupRecoveryPending = false;
        if (playerView != null) {
            playerView.removeCallbacks(applyPendingKeySeek);
        }
        pendingKeySeekPosition = C.TIME_UNSET;
        catchupSeekLoadControl = null;
        liveStreamSeekLoadControl = null;
        catchupHlsPlayback = false;
        catchupHasPlayed = false;
        liveStreamDetectionState = new LiveStreamDetectionDataSource.State();
        liveStreamHasPlayed = false;
        liveStreamRecoveryPending = false;
        liveStreamRecoveryAttemptStarted = false;
        liveStreamRecoveryAttempts = 0L;
        liveStreamRecoveryGeneration++;
        liveHlsSmartRecoveryGeneration++;
        if (playerView != null && liveHlsSmartRecoveryRunnable != null) {
            playerView.removeCallbacks(liveHlsSmartRecoveryRunnable);
        }
        liveHlsSmartRecoveryRunnable = null;
        if (playerView != null && liveStreamRecoveryWatchdogRunnable != null) {
            playerView.removeCallbacks(liveStreamRecoveryWatchdogRunnable);
        }
        liveStreamRecoveryWatchdogRunnable = null;
        catchupEdgeFrameHeld = false;
        lastPlaybackState = Player.STATE_IDLE;
        if (playerView != null) {
            // A newly selected item must not inherit the previous item's video frame.
            playerView.setKeepContentOnPlayerReset(false);
            playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER);
        }
        catchupRecoveryAttempts = 0;
        boolean isNetworkUri = Utils.isSupportedNetworkUri(mPrefs.mediaUri);
        haveMedia = mPrefs.mediaUri != null;

        if (player != null) {
            player.removeListener(playerListener);
            player.clearMediaItems();
            player.release();
            player = null;
        }

        trackSelector = new DefaultTrackSelector(this);
        if (mPrefs.tunneling) {
            trackSelector.setParameters(trackSelector.buildUponParameters()
                    .setTunnelingEnabled(true)
            );
        }
        switch (mPrefs.languageAudio) {
            case Prefs.TRACK_DEFAULT:
                break;
            case Prefs.TRACK_DEVICE:
                trackSelector.setParameters(trackSelector.buildUponParameters()
                        .setPreferredAudioLanguages(Utils.getDeviceLanguages())
                );
                break;
            default:
                trackSelector.setParameters(trackSelector.buildUponParameters()
                        .setPreferredAudioLanguages(mPrefs.languageAudio)
                );
        }
        final CaptioningManager captioningManager = (CaptioningManager) getSystemService(Context.CAPTIONING_SERVICE);
        if (!captioningManager.isEnabled()) {
            trackSelector.setParameters(trackSelector.buildUponParameters()
                    .setIgnoredTextSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            );
        }
        Locale locale = captioningManager.getLocale();
        if (locale != null) {
            trackSelector.setParameters(trackSelector.buildUponParameters()
                    .setPreferredTextLanguage(locale.getISO3Language())
            );
        }
        // https://github.com/google/ExoPlayer/issues/8571
        DefaultExtractorsFactory extractorsFactory = new DefaultExtractorsFactory()
                .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS)
                .setTsExtractorTimestampSearchBytes(1500 * TsExtractor.TS_PACKET_SIZE);
        @SuppressLint("WrongConstant") RenderersFactory renderersFactory = new DefaultRenderersFactory(this)
                .setExtensionRendererMode(mPrefs.decoderPriority)
                .setMapDV7ToHevc(mPrefs.mapDV7ToHevc);

        ExoPlayer.Builder playerBuilder = new ExoPlayer.Builder(this, renderersFactory)
                .setTrackSelector(trackSelector)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(this, extractorsFactory));

        if (haveMedia && isNetworkUri
                && mPrefs.mediaUri.getScheme() != null
                && mPrefs.mediaUri.getScheme().toLowerCase(Locale.ROOT).startsWith("http")) {
            HashMap<String, String> headers = new HashMap<>();
            String userInfo = mPrefs.mediaUri.getUserInfo();
            if (userInfo != null && userInfo.length() > 0 && userInfo.contains(":")) {
                headers.put("Authorization", "Basic " + Base64.encodeToString(userInfo.getBytes(), Base64.NO_WRAP));
            }
            DefaultHttpDataSource.Factory httpDataSourceFactory = new DefaultHttpDataSource.Factory();
            if (!headers.isEmpty()) {
                httpDataSourceFactory.setDefaultRequestProperties(headers);
            }
            // Inspect Stalker playlists, but pass ordinary live playlists through unchanged.
            GrowingHlsDataSource.Factory growingDataSourceFactory =
                    new GrowingHlsDataSource.Factory(httpDataSourceFactory,
                            isLikelyCatchupUrl(), isLikelyStalkerHlsUrl());
            String mediaPath = mPrefs.mediaUri.getPath();
            boolean isHlsSource = isLikelyStalkerHlsUrl()
                    || isLikelyLiveHlsUrl()
                    || MimeTypes.APPLICATION_M3U8.equals(mPrefs.mediaType)
                    || (mediaPath != null && mediaPath.toLowerCase(Locale.ROOT).endsWith(".m3u8"));
            if (isHlsSource) {
                boolean catchupHlsSource = isLikelyCatchupUrl();
                boolean liveHlsSource = !catchupHlsSource && isLikelyLiveHlsUrl();
                catchupHlsPlayback = catchupHlsSource;
                playerView.setKeepContentOnPlayerReset(catchupHlsPlayback);
                // Hide the center buffering spinner for catch-up HLS.
                // This is a UI-only change: Media3 still buffers and retries normally.
                playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER);
                HlsDiagnostics.log("CATCHUP_FRAME_HOLD_CONFIG enabled=" + catchupHlsPlayback
                        + " keepContentOnReset=" + catchupHlsPlayback
                        + " bufferingMode=NEVER");
                if (catchupHlsSource) {
                    // Keep the proven catch-up reserve and seek-start threshold unchanged.
                    catchupSeekLoadControl = new SeekAwareLoadControl();
                    playerBuilder.setLoadControl(catchupSeekLoadControl);
                } else if (liveHlsSource) {
                    // Live HLS gets its own moderate reserve. Startup and rebuffer
                    // thresholds remain 4s/8s; only a post-seek start can use 2s.
                    // This is separate from the larger catch-up buffer and its 1s seek.
                    liveStreamSeekLoadControl = new SeekAwareLoadControl(
                            20_000, 30_000, 2_000L);
                    playerBuilder.setLoadControl(liveStreamSeekLoadControl);
                    HlsDiagnostics.log("LIVE_HLS_CONFIG enabled=true minBufferMs=20000"
                            + " maxBufferMs=30000 startupBufferMs=4000"
                            + " rebufferMs=8000 seekBufferMs=2000"
                            + " backgroundPlaylistRefresh=true");
                }

                // Segment recovery remains available to every network HLS stream.
                // Catch-up keeps its existing playlist normalization and 3.5s refresh.
                // Recognized live HLS gets a separate, cadence-aware background refresh.
                // The live refresher validates the manifest and stops for VOD HLS.
                // MPEG-TS is handled separately by live stream reconnect recovery.
                CatchupHlsRecovery.LiveHlsRecoveryListener liveHlsRecoveryListener =
                        liveHlsSource ? (serverHost, consecutiveTimeouts, latestMediaSequence) -> {
                            CustomPlayerView targetPlayerView = playerView;
                            if (targetPlayerView == null) return;
                            targetPlayerView.post(() -> {
                                if (isFinishing() || isDestroyed() || isLikelyCatchupUrl()
                                        || !isLikelyLiveHlsUrl()) {
                                    return;
                                }
                                scheduleLiveHlsSmartRecoveryCheck(
                                        serverHost, consecutiveTimeouts, latestMediaSequence);
                            });
                        } : null;
                playerBuilder.setMediaSourceFactory(
                        CatchupHlsRecovery.createFactory(
                                growingDataSourceFactory, true, catchupHlsSource,
                                liveHlsSource, getActiveHlsSeekLoadControl(),
                                liveHlsRecoveryListener));
            } else {
                boolean liveTransportStreamSource = isLikelyLiveTransportStreamUrl();
                if (liveTransportStreamSource) {
                    liveStreamSeekLoadControl = new SeekAwareLoadControl(
                            20_000, 30_000, 2_000L);
                    playerBuilder.setLoadControl(liveStreamSeekLoadControl);
                    HlsDiagnostics.log("LIVE_MPEGTS_CONFIG enabled=true"
                            + " minBufferMs=20000 maxBufferMs=30000"
                            + " startupBufferMs=4000 rebufferMs=8000"
                            + " seekBufferMs=2000");
                }
                DataSource.Factory liveDetectionDataSourceFactory =
                        new LiveStreamDetectionDataSource.Factory(
                                growingDataSourceFactory, liveStreamDetectionState);
                playerBuilder.setMediaSourceFactory(new DefaultMediaSourceFactory(
                        liveDetectionDataSourceFactory, extractorsFactory));
            }
        }

        player = playerBuilder.build();

        AudioAttributes audioAttributes = new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build();
        player.setAudioAttributes(audioAttributes, true);

        if (mPrefs.skipSilence) {
            player.setSkipSilenceEnabled(true);
        }

        youTubeOverlay.player(player);
        playerView.setPlayer(player);

        if (mediaSession != null) {
            mediaSession.release();
        }

        if (player.canAdvertiseSession()) {
            try {
                mediaSession = new MediaSession.Builder(this, player).build();
            } catch (IllegalStateException e) {
                e.printStackTrace();
            }
        }

        playerView.setControllerShowTimeoutMs(-1);

        locked = false;

        if (haveMedia) {
            if (isNetworkUri) {
                timeBar.setBufferedColor(DefaultTimeBar.DEFAULT_BUFFERED_COLOR);
            } else {
                // https://github.com/google/ExoPlayer/issues/5765
                timeBar.setBufferedColor(0x33FFFFFF);
            }

            playerView.setResizeMode(mPrefs.resizeMode);

            if (mPrefs.resizeMode == AspectRatioFrameLayout.RESIZE_MODE_ZOOM) {
                playerView.setScale(mPrefs.scale);
            } else {
                playerView.setScale(1.f);
            }
            updatebuttonAspectRatioIcon();

            Uri playbackUri = getPlaybackUri();
            MediaItem.Builder mediaItemBuilder = new MediaItem.Builder()
                    .setUri(playbackUri)
                    .setMimeType(isPhpTimeshiftUrl() ? MimeTypes.APPLICATION_M3U8 : mPrefs.mediaType);
            if (isLikelyCatchupUrl()) {
                // Keep catch-up playback at the beginning of the growing EVENT playlist.
                mediaItemBuilder.setLiveConfiguration(new MediaItem.LiveConfiguration.Builder()
                        .setTargetOffsetMs(7L * 24L * 60L * 60L * 1000L)
                        .build());
            }
            String title;
            if (apiTitle != null) {
                title = apiTitle;
            } else {
                title = Utils.getFileName(PlayerActivity.this, mPrefs.mediaUri);
            }
            if (title != null) {
                final MediaMetadata mediaMetadata = new MediaMetadata.Builder()
                        .setTitle(title)
                        .setDisplayTitle(title)
                        .build();
                mediaItemBuilder.setMediaMetadata(mediaMetadata);
            }
            if (apiAccess && apiSubs.size() > 0) {
                mediaItemBuilder.setSubtitleConfigurations(apiSubs);
            } else if (mPrefs.subtitleUri != null && Utils.fileExists(this, mPrefs.subtitleUri)) {
                MediaItem.SubtitleConfiguration subtitle = SubtitleUtils.buildSubtitle(this, mPrefs.subtitleUri, null, true);
                mediaItemBuilder.setSubtitleConfigurations(Collections.singletonList(subtitle));
            }
            player.setMediaItem(mediaItemBuilder.build(), mPrefs.getPosition());

            try {
                if (loudnessEnhancer != null) {
                    loudnessEnhancer.release();
                }
                loudnessEnhancer = new LoudnessEnhancer(player.getAudioSessionId());
            } catch (Exception e) {
                e.printStackTrace();
            }

            notifyAudioSessionUpdate(true);

            videoLoading = true;

            updateLoading(true);

            if (mPrefs.getPosition() == 0L || apiAccess || apiAccessPartial) {
                play = true;
            }

            if (apiTitle != null) {
                titleView.setText(apiTitle);
            } else {
                titleView.setText(Utils.getFileName(this, mPrefs.mediaUri));
            }
            titleView.setVisibility(View.VISIBLE);

            updateButtons(true);

            ((DoubleTapPlayerView)playerView).setDoubleTapEnabled(true);

            if (!apiAccess) {
                if (nextUriThread != null) {
                    nextUriThread.interrupt();
                }
                nextUri = null;
                nextUriThread = new Thread(() -> {
                    Uri uri = findNext();
                    if (!Thread.currentThread().isInterrupted()) {
                        nextUri = uri;
                    }
                });
                nextUriThread.start();
            }

            player.setHandleAudioBecomingNoisy(!isTvBox);
//            mediaSession.setActive(true);
        } else {
            playerView.showController();
        }

        player.addListener(playerListener);
        player.prepare();

        if (restorePlayState) {
            restorePlayState = false;
            playerView.showController();
            playerView.setControllerShowTimeoutMs(PlayerActivity.CONTROLLER_TIMEOUT);
            player.setPlayWhenReady(true);
        }
    }

    private void savePlayer() {
        if (player != null) {
            mPrefs.updateBrightness(mBrightnessControl.currentBrightnessLevel);
            mPrefs.updateOrientation();

            if (haveMedia) {
                // Prevent overwriting temporarily inaccessible media position
                if (player.isCurrentMediaItemSeekable()) {
                    mPrefs.updatePosition(player.getCurrentPosition());
                }
                mPrefs.updateMeta(getSelectedTrack(C.TRACK_TYPE_AUDIO),
                        getSelectedTrack(C.TRACK_TYPE_TEXT),
                        playerView.getResizeMode(),
                        playerView.getVideoSurfaceView().getScaleX(),
                        player.getPlaybackParameters().speed);
            }
        }
    }

    public void releasePlayer() {
        releasePlayer(true);
    }

    public void releasePlayer(boolean save) {
        stopCatchupStallWatchdog();
        catchupRecoveryGeneration++;
        catchupRecoveryPending = false;
        liveStreamRecoveryGeneration++;
        liveStreamRecoveryPending = false;
        liveStreamRecoveryAttemptStarted = false;
        liveHlsSmartRecoveryGeneration++;
        if (playerView != null && liveHlsSmartRecoveryRunnable != null) {
            playerView.removeCallbacks(liveHlsSmartRecoveryRunnable);
        }
        liveHlsSmartRecoveryRunnable = null;
        if (save) {
            savePlayer();
        }

        if (player != null) {
            notifyAudioSessionUpdate(false);

//            mediaSession.setActive(false);
            if (mediaSession != null) {
                mediaSession.release();
            }

            if (player.isPlaying() && restorePlayStateAllowed) {
                restorePlayState = true;
            }
            player.removeListener(playerListener);
            player.clearMediaItems();
            player.release();
            player = null;
        }
        titleView.setVisibility(View.GONE);
        updateButtons(false);
    }

    /**
     * Xtream-compatible panels expose PHP timeshift as HLS when extension=m3u8
     * is supplied. The stored URI is left unchanged.
     */
    private boolean isPhpTimeshiftUrl() {
        if (mPrefs == null || mPrefs.mediaUri == null) return false;
        String path = mPrefs.mediaUri.getPath();
        return path != null && path.toLowerCase(Locale.ROOT).endsWith("/timeshift.php")
                && mPrefs.mediaUri.getQueryParameter("username") != null
                && mPrefs.mediaUri.getQueryParameter("password") != null
                && mPrefs.mediaUri.getQueryParameter("stream") != null
                && mPrefs.mediaUri.getQueryParameter("start") != null
                && mPrefs.mediaUri.getQueryParameter("duration") != null;
    }

    private Uri getPlaybackUri() {
        Uri original = mPrefs.mediaUri;
        if (!isPhpTimeshiftUrl()) return original;
        String extension = original.getQueryParameter("extension");
        if (extension != null && !extension.isEmpty()) return original;
        return original.buildUpon().appendQueryParameter("extension", "m3u8").build();
    }

    private boolean isLikelyCatchupUrl() {
        if (mPrefs == null || mPrefs.mediaUri == null
                || !Utils.isSupportedNetworkUri(mPrefs.mediaUri)) return false;

        Uri uri = mPrefs.mediaUri;
        String url = uri.toString().toLowerCase(Locale.ROOT);
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);

        if (url.contains("timeshift") || url.contains("catchup")
                || url.contains("catch-up") || url.contains("archive")
                || url.contains("playback") || path.contains("/timeshift/")
                || path.contains("/archive/")) {
            return true;
        }

        String[] catchupKeys = {"start", "utc", "lutc", "duration",
                "archive", "timeshift", "catchup", "shift"};
        for (String key : catchupKeys) {
            if (uri.getQueryParameter(key) != null) return true;
        }

        String command = uri.getQueryParameter("cmd");
        if (command != null) {
            String decodedCommand = command.toLowerCase(Locale.ROOT);
            if (decodedCommand.contains("timeshift") || decodedCommand.contains("archive")
                    || decodedCommand.contains("catchup") || decodedCommand.contains("utc=")
                    || decodedCommand.contains("lutc=") || decodedCommand.contains("start=")
                    || decodedCommand.contains("duration=")) {
                return true;
            }
        }

        String lastSegment = path.substring(path.lastIndexOf('/') + 1);
        // A standalone real_id is intentionally not treated as catch-up.
        return lastSegment.matches(".*index[-_][0-9]{8,}[-_][0-9]+\\.m3u8");
    }

    /**
     * Identify Stalker Portal HLS URLs. The data source verifies the response
     * content before it inspects or rewrites any playlist.
     */
    private boolean isLikelyStalkerHlsUrl() {
        if (mPrefs == null || mPrefs.mediaUri == null
                || !Utils.isSupportedNetworkUri(mPrefs.mediaUri)) return false;
        Uri uri = mPrefs.mediaUri;
        String url = uri.toString().toLowerCase(Locale.ROOT);
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        return path.contains("stalker_portal")
                || path.endsWith("/play/live.php")
                || path.endsWith("/play/timeshift.php")
                || path.endsWith("/timeshift.php")
                || "m3u8".equalsIgnoreCase(uri.getQueryParameter("extension"))
                || uri.getQueryParameter("mac") != null
                || uri.getQueryParameter("stb") != null
                || (uri.getQueryParameter("type") != null
                    && uri.getQueryParameter("action") != null)
                || url.contains("real_id=");
    }

    /**
     * Identify non-catch-up HLS streams independently of the IPTV provider.
     * A normal M3U channel entry may point directly to any .m3u8 URL.
     * Known VOD paths are excluded; the actual playlist is checked for VOD/ENDLIST
     * before the additional background refresher remains active.
     */
    private boolean isLikelyLiveHlsUrl() {
        if (mPrefs == null || mPrefs.mediaUri == null
                || !Utils.isSupportedNetworkUri(mPrefs.mediaUri)
                || isLikelyCatchupUrl()) {
            return false;
        }

        Uri uri = mPrefs.mediaUri;
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        String type = uri.getQueryParameter("type");
        String action = uri.getQueryParameter("action");
        boolean knownVodPath = path.contains("/movie/") || path.contains("/movies/")
                || path.contains("/vod/") || path.contains("/series/")
                || path.contains("/recording/") || path.contains("/recordings/");
        if (knownVodPath) return false;

        boolean hlsIndicator = MimeTypes.APPLICATION_M3U8.equals(mPrefs.mediaType)
                || path.endsWith(".m3u8")
                || "m3u8".equalsIgnoreCase(uri.getQueryParameter("extension"))
                || "m3u8".equalsIgnoreCase(uri.getQueryParameter("output"));
        boolean stalkerItv = "itv".equalsIgnoreCase(type) && isLikelyStalkerHlsUrl()
                || (path.contains("stalker_portal")
                    && ("create_link".equalsIgnoreCase(action)
                        || uri.getQueryParameter("mac") != null
                        || uri.getQueryParameter("stb") != null));
        return hlsIndicator || stalkerItv;
    }

    /**
     * Recognize common live MPEG-TS URLs from ordinary M3U playlists as well as
     * Xtream/Stalker URLs. Extensionless streams are detected from HTTP headers
     * by LiveStreamDetectionDataSource once the first response is opened.
     */
    private boolean isLikelyLiveTransportStreamUrl() {
        if (mPrefs == null || mPrefs.mediaUri == null
                || !Utils.isSupportedNetworkUri(mPrefs.mediaUri)
                || isLikelyCatchupUrl()) {
            return false;
        }

        Uri uri = mPrefs.mediaUri;
        String path = uri.getPath() == null ? "" : uri.getPath().toLowerCase(Locale.ROOT);
        boolean knownVodPath = path.contains("/movie/") || path.contains("/movies/")
                || path.contains("/vod/") || path.contains("/series/")
                || path.contains("/recording/") || path.contains("/recordings/");
        if (knownVodPath) return false;

        String type = uri.getQueryParameter("type");
        String action = uri.getQueryParameter("action");
        boolean mpegTsExtension = path.endsWith(".ts") || path.endsWith(".m2ts")
                || path.endsWith(".mts") || path.endsWith(".mpegts");
        boolean livePath = path.contains("/live/") || path.endsWith("/live.php");
        boolean stalkerLive = path.contains("stalker_portal")
                && ("itv".equalsIgnoreCase(type) || "create_link".equalsIgnoreCase(action)
                    || uri.getQueryParameter("mac") != null
                    || uri.getQueryParameter("stb") != null);
        return (mpegTsExtension || livePath || stalkerLive)
                && !path.endsWith(".m3u8");
    }

    private boolean isLikelyLiveMpegTsStream() {
        return isLikelyLiveTransportStreamUrl()
                || (liveStreamDetectionState != null
                    && liveStreamDetectionState.isLiveMpegTs());
    }

    private boolean isLikelyLiveStream() {
        return !isLikelyCatchupUrl()
                && (isLikelyLiveHlsUrl() || isLikelyLiveMpegTsStream());
    }

    private void resetCatchupStallBaseline(long positionMs) {
        catchupLastProgressPositionMs = positionMs;
        catchupLastProgressRealtimeMs = android.os.SystemClock.elapsedRealtime();
    }

    private void stopCatchupStallWatchdog() {
        Runnable watchdog = catchupStallWatchdogRunnable;
        catchupStallWatchdogRunnable = null;
        if (playerView != null && watchdog != null) {
            playerView.removeCallbacks(watchdog);
        }
        catchupLastProgressPositionMs = C.TIME_UNSET;
        catchupLastProgressRealtimeMs = C.TIME_UNSET;
    }

    private void ensureCatchupStallWatchdog() {
        if (!catchupHlsPlayback || playerView == null || catchupStallWatchdogRunnable != null) {
            return;
        }
        ExoPlayer currentPlayer = player;
        resetCatchupStallBaseline(currentPlayer == null
                ? C.TIME_UNSET : currentPlayer.getCurrentPosition());

        Runnable watchdog = new Runnable() {
            @Override
            public void run() {
                if (catchupStallWatchdogRunnable != this) return;
                ExoPlayer current = player;
                CustomPlayerView targetView = playerView;
                if (current == null || targetView == null || isFinishing() || isDestroyed()
                        || !catchupHlsPlayback) {
                    stopCatchupStallWatchdog();
                    return;
                }

                long now = android.os.SystemClock.elapsedRealtime();
                long positionMs = current.getCurrentPosition();
                int state = current.getPlaybackState();
                boolean seekInProgress = isScrubbing
                        || (catchupSeekLoadControl != null
                            && catchupSeekLoadControl.isSeekOverrideActive());

                if (!current.getPlayWhenReady() || !catchupHasPlayed
                        || state == Player.STATE_ENDED || seekInProgress) {
                    resetCatchupStallBaseline(positionMs);
                } else if (catchupLastProgressPositionMs == C.TIME_UNSET
                        || positionMs != catchupLastProgressPositionMs) {
                    resetCatchupStallBaseline(positionMs);
                } else {
                    long bufferedPositionMs = current.getBufferedPosition();
                    long bufferAheadMs = bufferedPositionMs == C.TIME_UNSET
                            ? C.TIME_UNSET : Math.max(0L, bufferedPositionMs - positionMs);
                    boolean waitingAtGrowingEdge = catchupEdgeFrameHeld
                            || (state == Player.STATE_BUFFERING
                                && bufferAheadMs != C.TIME_UNSET
                                && bufferAheadMs <= CATCHUP_EDGE_BUFFER_AHEAD_MS);
                    if (waitingAtGrowingEdge) {
                        // This is the intentional Catch-up edge hold, not a transport stall.
                        resetCatchupStallBaseline(positionMs);
                    } else if (!catchupRecoveryPending
                            && now - catchupLastProgressRealtimeMs >= CATCHUP_STALL_TIMEOUT_MS) {
                        HlsDiagnostics.log("CATCHUP_STALL_CONFIRMED positionMs=" + positionMs
                                + " bufferedPositionMs=" + bufferedPositionMs
                                + " bufferAheadMs=" + bufferAheadMs
                                + " playbackState=" + state
                                + " isPlaying=" + current.isPlaying()
                                + " playWhenReady=" + current.getPlayWhenReady()
                                + " stalledMs=" + (now - catchupLastProgressRealtimeMs));
                        resetCatchupStallBaseline(positionMs);
                        recoverCatchupPlayback("watchdog_stall", positionMs);
                    }
                }

                if (catchupStallWatchdogRunnable == this && playerView != null) {
                    playerView.postDelayed(this, CATCHUP_STALL_CHECK_INTERVAL_MS);
                }
            }
        };
        catchupStallWatchdogRunnable = watchdog;
        playerView.postDelayed(watchdog, CATCHUP_STALL_CHECK_INTERVAL_MS);
        HlsDiagnostics.log("CATCHUP_STALL_WATCHDOG_STARTED checkIntervalMs="
                + CATCHUP_STALL_CHECK_INTERVAL_MS + " timeoutMs=" + CATCHUP_STALL_TIMEOUT_MS);
    }

    private class PlayerListener implements Player.Listener {
        @Override
        public void onAudioSessionIdChanged(int audioSessionId) {
            try {
                if (loudnessEnhancer != null) {
                    loudnessEnhancer.release();
                }
                loudnessEnhancer = new LoudnessEnhancer(audioSessionId);
            } catch (Exception e) {
                e.printStackTrace();
            }
            notifyAudioSessionUpdate(true);
        }

        @Override
        public void onIsPlayingChanged(boolean isPlaying) {
            playerView.setKeepScreenOn(isPlaying);
            if (isPlaying && catchupHlsPlayback) {
                catchupHasPlayed = true;
                ensureCatchupStallWatchdog();
            }
            if (isPlaying && isLikelyLiveStream()) {
                // isPlaying can become true briefly even when the media position
                // is frozen. Recovery is confirmed only by the progress watchdog.
                liveStreamHasPlayed = true;
            }
            SeekAwareLoadControl activeSeekLoadControl = getActiveHlsSeekLoadControl();
            if (isPlaying && activeSeekLoadControl != null) {
                activeSeekLoadControl.onPlaybackStarted(
                        player != null ? player.getCurrentPosition() : C.TIME_UNSET);
            }

            if (Utils.isPiPSupported(PlayerActivity.this)) {
                if (isPlaying) {
                    updatePictureInPictureActions(R.drawable.ic_pause_24dp, R.string.exo_controls_pause_description, CONTROL_TYPE_PAUSE, REQUEST_PAUSE);
                } else {
                    updatePictureInPictureActions(R.drawable.ic_play_arrow_24dp, R.string.exo_controls_play_description, CONTROL_TYPE_PLAY, REQUEST_PLAY);
                }
            }

            if (!isScrubbing) {
                if (isPlaying) {
                    if (shortControllerTimeout) {
                        playerView.setControllerShowTimeoutMs(CONTROLLER_TIMEOUT / 3);
                        shortControllerTimeout = false;
                        restoreControllerTimeout = true;
                    } else {
                        playerView.setControllerShowTimeoutMs(CONTROLLER_TIMEOUT);
                    }
                } else {
                    playerView.setControllerShowTimeoutMs(-1);
                }
            }

            if (!isPlaying) {
                PlayerActivity.locked = false;
            }
        }

        @Override
        public void onTimelineChanged(Timeline timeline, int reason) {
            if (timeline.getWindowCount() > 0) {
                Timeline.Window window = timeline.getWindow(0, new Timeline.Window());
                HlsDiagnostics.log("TIMELINE_CHANGED reason=" + reason
                        + " windows=" + timeline.getWindowCount()
                        + " positionMs=" + (player != null ? player.getCurrentPosition() : -1)
                        + " durationMs=" + (player != null ? player.getDuration() : -1)
                        + " seekable=" + window.isSeekable
                        + " dynamic=" + window.isDynamic
                        + " windowDurationMs=" + window.getDurationMs()
                        + " defaultPositionMs=" + window.getDefaultPositionMs());
            } else {
                HlsDiagnostics.log("TIMELINE_CHANGED reason=" + reason + " windows=0");
            }
        }

        @Override
        public void onIsLoadingChanged(boolean isLoading) {
            HlsDiagnostics.log("PLAYER_LOADING isLoading=" + isLoading
                    + " positionMs=" + (player != null ? player.getCurrentPosition() : -1));
        }

        @SuppressLint("SourceLockedOrientationActivity")
        @Override
        public void onPlaybackStateChanged(int state) {
            final int previousState = lastPlaybackState;
            if (catchupHlsPlayback && player != null
                    && state == Player.STATE_BUFFERING
                    && previousState == Player.STATE_READY
                    && catchupHasPlayed
                    && player.getPlayWhenReady()) {
                long currentPositionMs = player.getCurrentPosition();
                long bufferedPositionMs = player.getBufferedPosition();
                long bufferAheadMs = bufferedPositionMs == C.TIME_UNSET
                        ? C.TIME_UNSET : Math.max(0L, bufferedPositionMs - currentPositionMs);
                if (bufferAheadMs != C.TIME_UNSET
                        && bufferAheadMs <= CATCHUP_EDGE_BUFFER_AHEAD_MS) {
                    catchupEdgeFrameHeld = true;
                    // Keep the last decoded picture visible while Media3 waits for the
                    // next appended HLS segment. Do not pause or seek: playWhenReady stays
                    // true, so Media3 resumes automatically when the playlist advances.
                    playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER);
                    HlsDiagnostics.log("CATCHUP_EDGE_FRAME_HOLD_START positionMs="
                            + currentPositionMs + " bufferedPositionMs=" + bufferedPositionMs
                            + " bufferAheadMs=" + bufferAheadMs
                            + " previousState=" + previousState
                            + " seekOverrideActive=" + (catchupSeekLoadControl != null
                                && catchupSeekLoadControl.isSeekOverrideActive())
                            + " seekGeneration=" + (catchupSeekLoadControl == null
                                ? -1L : catchupSeekLoadControl.getSeekGeneration()));
                }
            }
            if (catchupHlsPlayback && catchupEdgeFrameHeld && state == Player.STATE_READY) {
                catchupEdgeFrameHeld = false;
                HlsDiagnostics.log("CATCHUP_EDGE_FRAME_HOLD_END positionMs="
                        + (player != null ? player.getCurrentPosition() : -1L)
                        + " bufferedPositionMs="
                        + (player != null ? player.getBufferedPosition() : -1L));
            }
            lastPlaybackState = state;
            HlsDiagnostics.log("PLAYER_STATE state=" + state
                    + " positionMs=" + (player != null ? player.getCurrentPosition() : -1)
                    + " durationMs=" + (player != null ? player.getDuration() : -1)
                    + " isLoading=" + (player != null && player.isLoading()));
            // Clear the buffering overlay whenever Media3 becomes ready again.
            // This also restores the Play/Pause control after catch-up HLS recovery.
            if (state == Player.STATE_READY) {
                if (catchupHlsPlayback && player != null) {
                    resetCatchupStallBaseline(player.getCurrentPosition());
                    ensureCatchupStallWatchdog();
                }
                SeekAwareLoadControl activeSeekLoadControl = getActiveHlsSeekLoadControl();
                if (activeSeekLoadControl != null && player != null) {
                    activeSeekLoadControl.onPlaybackReady(player.getCurrentPosition());
                }
                updateLoading(false);
            }

            boolean isNearEnd = false;
            final long duration = player.getDuration();
            if (duration != C.TIME_UNSET) {
                final long position = player.getCurrentPosition();
                if (position + 4000 >= duration) {
                    isNearEnd = true;
                }
            }
            setEndControlsVisible(haveMedia && (state == Player.STATE_ENDED || isNearEnd));

            if (state == Player.STATE_READY) {
                frameRendered = true;

                if (videoLoading) {
                    videoLoading = false;

                    if (mPrefs.orientation == Utils.Orientation.UNSPECIFIED) {
                        mPrefs.orientation = Utils.getNextOrientation(mPrefs.orientation);
                        Utils.setOrientation(PlayerActivity.this, mPrefs.orientation);
                    }

                    final Format format = player.getVideoFormat();

                    if (format != null) {
                        if (!isTvBox && mPrefs.orientation == Utils.Orientation.VIDEO) {
                            if (Utils.isPortrait(format)) {
                                PlayerActivity.this.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
                            } else {
                                PlayerActivity.this.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
                            }
                            updateButtonRotation();
                        }

                        updateSubtitleViewMargin(format);
                    }

                    if (duration != C.TIME_UNSET && duration > TimeUnit.MINUTES.toMillis(20)) {
                        timeBar.setKeyTimeIncrement(TimeUnit.MINUTES.toMillis(1));
                    } else {
                        timeBar.setKeyCountIncrement(20);
                    }

                    boolean switched = false;
                    if (mPrefs.frameRateMatching) {
                        if (play) {
                            if (displayManager == null) {
                                displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
                            }
                            if (displayListener == null) {
                                displayListener = new DisplayManager.DisplayListener() {
                                    @Override
                                    public void onDisplayAdded(int displayId) {

                                    }

                                    @Override
                                    public void onDisplayRemoved(int displayId) {

                                    }

                                    @Override
                                    public void onDisplayChanged(int displayId) {
                                        if (play) {
                                            play = false;
                                            displayManager.unregisterDisplayListener(this);
                                            if (player != null) {
                                                player.play();
                                            }
                                            if (playerView != null) {
                                                playerView.hideController();
                                            }
                                        }
                                    }
                                };
                            }
                            displayManager.registerDisplayListener(displayListener, null);
                        }
                        switched = Utils.switchFrameRate(PlayerActivity.this, mPrefs.mediaUri, play);
                    }
                    if (!switched) {
                        if (displayManager != null) {
                            displayManager.unregisterDisplayListener(displayListener);
                        }
                        if (play) {
                            play = false;
                            player.play();
                            playerView.hideController();
                        }
                    }

                    updateLoading(false);

                    if (mPrefs.speed <= 0.99f || mPrefs.speed >= 1.01f) {
                        player.setPlaybackSpeed(mPrefs.speed);
                    }
                    if (!apiAccess) {
                        setSelectedTracks(mPrefs.subtitleTrackId, mPrefs.audioTrackId);
                    }
                }
            } else if (state == Player.STATE_ENDED) {
                if (player != null && player.getPlayWhenReady() && liveStreamHasPlayed
                        && isLikelyLiveMpegTsStream()
                        && (player.getDuration() == C.TIME_UNSET
                            || !player.isCurrentMediaItemSeekable())
                        && recoverLiveStream()) {
                    return;
                }
                playbackFinished = true;
                if (apiAccess) {
                    finish();
                }
            }
        }

        @Override
        public void onPlayerError(PlaybackException error) {
            HlsDiagnostics.log("PLAYER_ERROR code=" + error.errorCode
                    + " details=" + CatchupHlsRecovery.describeHttpFailure(error));
            updateLoading(false);
            if (error instanceof ExoPlaybackException) {
                final ExoPlaybackException exoPlaybackException = (ExoPlaybackException) error;
                if (exoPlaybackException.type == ExoPlaybackException.TYPE_SOURCE) {
                    if (isLikelyCatchupUrl() && recoverCatchupPlayback()) {
                        return;
                    }
                    if (isLikelyLiveStream()) {
                        // A source error after a scheduled reopen means that reopen
                        // did not recover the channel. Allow the next bounded attempt.
                        if (liveStreamRecoveryPending && liveStreamRecoveryAttemptStarted) {
                            HlsDiagnostics.log("LIVE_STREAM_RECOVERY_ATTEMPT_FAILED");
                            liveStreamRecoveryPending = false;
                            liveStreamRecoveryAttemptStarted = false;
                        }
                        if (recoverLiveStream()) return;
                    }
                    releasePlayer(false);
                    return;
                }
                if (controllerVisible && controllerVisibleFully) {
                    showError(exoPlaybackException);
                } else {
                    errorToShow = exoPlaybackException;
                }
            }
        }
    }

    /**
     * Recreates the catch-up media source after a fatal HLS source error.
     * Recreating the source makes Media3 request the playlist again, while
     * keeping the current playback position. Retries continue with a capped
     * delay for this item; they stop naturally when the player/activity closes.
     *
     * This deliberately applies only to recognized catch-up URLs. Normal live
     * channels and local files keep the original error handling.
     */
    private boolean recoverCatchupPlayback() {
        return recoverCatchupPlayback("source_error", C.TIME_UNSET);
    }

    private boolean recoverCatchupPlayback(String reason, long requestedResumePositionMs) {
        if (player == null || mPrefs.mediaUri == null || playerView == null
                || isFinishing() || isDestroyed()) {
            return false;
        }
        if (catchupRecoveryPending) {
            HlsDiagnostics.log("CATCHUP_RECOVERY_ALREADY_PENDING reason=" + reason);
            return true;
        }

        final long resumePositionMs = requestedResumePositionMs == C.TIME_UNSET
                ? Math.max(0L, player.getCurrentPosition())
                : Math.max(0L, requestedResumePositionMs);
        final boolean shouldResume = player.getPlayWhenReady();
        final MediaItem retryItem = player.getCurrentMediaItem() != null
                ? player.getCurrentMediaItem()
                : MediaItem.fromUri(mPrefs.mediaUri);

        catchupRecoveryAttempts++;
        final long recoveryGeneration = ++catchupRecoveryGeneration;
        catchupRecoveryPending = true;
        // Preserve the established capped delay for fatal source recovery.
        final long delayMs = Math.min(250L << Math.min(catchupRecoveryAttempts - 1, 4), 3000L);
        HlsDiagnostics.log("CATCHUP_RECOVERY_SCHEDULED reason=" + reason
                + " attempt=" + catchupRecoveryAttempts
                + " resumePositionMs=" + resumePositionMs
                + " shouldResume=" + shouldResume
                + " delayMs=" + delayMs);
        updateLoading(true);

        playerView.postDelayed(() -> {
            if (recoveryGeneration != catchupRecoveryGeneration) return;
            if (player == null || playerView == null || isFinishing() || isDestroyed()) {
                catchupRecoveryPending = false;
                return;
            }
            try {
                // Recreate the HLS source, but always continue from the position saved
                // when this recovery was scheduled. Do not jump to the live/growing edge.
                player.setMediaItem(retryItem, resumePositionMs);
                player.prepare();
                player.setPlayWhenReady(shouldResume);
                catchupRecoveryPending = false;
                resetCatchupStallBaseline(resumePositionMs);
                HlsDiagnostics.log("CATCHUP_RECOVERY_RECONNECTED reason=" + reason
                        + " resumePositionMs=" + resumePositionMs
                        + " shouldResume=" + shouldResume);
            } catch (Exception e) {
                catchupRecoveryPending = false;
                e.printStackTrace();
                // Let the normal player error path decide whether another
                // catch-up recovery is possible.
                releasePlayer(false);
            }
        }, delayMs);
        return true;
    }

    /**
     * Waits for real playback progress after the segment server is identified as
     * unreachable. This avoids tearing down a stream that is still consuming
     * buffered media, while also ensuring a later stall is not ignored.
     */
    private void scheduleLiveHlsSmartRecoveryCheck(String serverHost,
                                                   int consecutiveTimeouts,
                                                   long latestMediaSequence) {
        if (player == null || playerView == null || isFinishing() || isDestroyed()
                || isLikelyCatchupUrl() || !isLikelyLiveHlsUrl()) {
            return;
        }
        if (!player.getPlayWhenReady()) {
            HlsDiagnostics.log("LIVE_HLS_SMART_RECOVERY_SKIPPED reason=user_paused"
                    + " host=" + serverHost);
            return;
        }
        if (liveHlsSmartRecoveryRunnable != null) {
            HlsDiagnostics.log("LIVE_HLS_SMART_RECOVERY_MONITOR_ALREADY_ACTIVE");
            return;
        }

        final long generation = ++liveHlsSmartRecoveryGeneration;
        final long startedAtMs = android.os.SystemClock.elapsedRealtime();
        final long[] lastProgressAtMs = {startedAtMs};
        // Live HLS can temporarily report a negative window-relative position.
        // Keep the raw value so movement is not flattened to zero.
        final long[] lastPositionMs = {player.getCurrentPosition()};
        final long stallThresholdMs = 3_000L;

        Runnable monitor = new Runnable() {
            @Override
            public void run() {
                if (generation != liveHlsSmartRecoveryGeneration
                        || player == null || playerView == null
                        || isFinishing() || isDestroyed()
                        || isLikelyCatchupUrl() || !isLikelyLiveHlsUrl()) {
                    if (liveHlsSmartRecoveryRunnable == this) {
                        liveHlsSmartRecoveryRunnable = null;
                    }
                    return;
                }

                if (!player.getPlayWhenReady()) {
                    HlsDiagnostics.log("LIVE_HLS_SMART_RECOVERY_SKIPPED reason=user_paused"
                            + " host=" + serverHost);
                    liveHlsSmartRecoveryRunnable = null;
                    return;
                }

                final long nowMs = android.os.SystemClock.elapsedRealtime();
                final long positionMs = player.getCurrentPosition();
                final boolean isPlaying = player.isPlaying();
                final int playbackState = player.getPlaybackState();

                // A live HLS window can rebase the position in either direction.
                // Any real position change while isPlaying indicates timeline motion;
                // a flat position while playback is expected is the reliable stall.
                if (isPlaying && positionMs != lastPositionMs[0]) {
                    lastPositionMs[0] = positionMs;
                    lastProgressAtMs[0] = nowMs;
                }

                final long noProgressMs = nowMs - lastProgressAtMs[0];
                final boolean stalled = noProgressMs >= stallThresholdMs;

                if (stalled) {
                    HlsDiagnostics.log("LIVE_HLS_SMART_RECOVERY_STALL_CONFIRMED host="
                            + serverHost
                            + " consecutiveTimeouts=" + consecutiveTimeouts
                            + " mediaSequence=" + latestMediaSequence
                            + " playbackState=" + playbackState
                            + " isPlaying=" + isPlaying
                            + " positionMs=" + positionMs
                            + " noProgressMs=" + noProgressMs);
                    liveHlsSmartRecoveryRunnable = null;
                    recoverLiveStream();
                    return;
                }

                // Keep this watchdog alive for the lifetime of the Live HLS item.
                // A finite monitor can expire while the player is still consuming
                // buffered media, just before the next missing segment stops playback.
                playerView.postDelayed(this, 1_000L);
            }
        };

        liveHlsSmartRecoveryRunnable = monitor;
        HlsDiagnostics.log("LIVE_HLS_SMART_RECOVERY_MONITOR_STARTED host=" + serverHost
                + " consecutiveTimeouts=" + consecutiveTimeouts
                + " mediaSequence=" + latestMediaSequence
                + " stallThresholdMs=" + stallThresholdMs
                + " waitForActualStall=true");
        playerView.postDelayed(monitor, 1_000L);
    }

    /**
     * Reopens a generic live channel after a fatal source error or a clean-ended
     * unbounded MPEG-TS response. Unlike catch-up, it deliberately starts a new
     * live session at the provider's current live edge instead of seeking to an
     * old byte/time position. Catch-up recovery remains completely separate.
     */
    private boolean recoverLiveStream() {
        if (player == null || mPrefs == null || mPrefs.mediaUri == null || playerView == null
                || isLikelyCatchupUrl() || isFinishing() || isDestroyed()) {
            return false;
        }
        // A timeout monitor and Media3 may report the same source failure close
        // together. Keep only one delayed reopen active for the same incident.
        if (liveStreamRecoveryPending) {
            HlsDiagnostics.log("LIVE_STREAM_RECOVERY_ALREADY_PENDING");
            return true;
        }

        final boolean shouldResume = player.getPlayWhenReady();
        final MediaItem retryItem = player.getCurrentMediaItem() != null
                ? player.getCurrentMediaItem()
                : MediaItem.fromUri(mPrefs.mediaUri);

        liveStreamRecoveryAttempts++;
        final long delayMs = Math.min(500L << Math.min(liveStreamRecoveryAttempts - 1L, 3L),
                4_000L);
        final long recoveryGeneration = ++liveStreamRecoveryGeneration;
        liveStreamRecoveryPending = true;
        liveStreamRecoveryAttemptStarted = false;
        HlsDiagnostics.log("LIVE_STREAM_RECOVERY_SCHEDULED attempt=" + liveStreamRecoveryAttempts
                + " delayMs=" + delayMs
                + " transport=auto-detected"
                + " resumeAtLiveEdge=true"
                + " shouldResume=" + shouldResume);
        updateLoading(true);

        playerView.postDelayed(() -> {
            if (recoveryGeneration != liveStreamRecoveryGeneration
                    || player == null || playerView == null
                    || isFinishing() || isDestroyed()
                    || mPrefs == null || mPrefs.mediaUri == null
                    || isLikelyCatchupUrl()) {
                return;
            }
            // Do not reopen an old item if it has already recovered by itself,
            // or if the user changed the play/pause state while the retry was waiting.
            if (!liveStreamRecoveryPending || player.getPlayWhenReady() != shouldResume) {
                liveStreamRecoveryPending = false;
                liveStreamRecoveryAttemptStarted = false;
                HlsDiagnostics.log("LIVE_STREAM_RECOVERY_CANCELLED reason=play_state_changed");
                return;
            }
            try {
                liveStreamRecoveryAttemptStarted = true;
                HlsDiagnostics.log("LIVE_STREAM_RECOVERY_ATTEMPT_STARTED attempt="
                        + liveStreamRecoveryAttempts);
                // Starting a fresh MediaItem resets the progressive extractor and
                // establishes a new HTTP connection. For HLS Media3 chooses the
                // current live position; for MPEG-TS the provider opens a new stream.
                player.setMediaItem(retryItem);
                player.prepare();
                player.setPlayWhenReady(shouldResume);

                if (!shouldResume) {
                    liveStreamRecoveryPending = false;
                    liveStreamRecoveryAttemptStarted = false;
                    HlsDiagnostics.log("LIVE_STREAM_RECOVERY_WATCHDOG_CANCELLED reason=user_paused");
                    return;
                }
                startLiveStreamRecoveryProgressWatchdog(recoveryGeneration);
            } catch (Exception error) {
                HlsDiagnostics.log("LIVE_STREAM_RECOVERY_FAILED "
                        + error.getClass().getSimpleName());
                error.printStackTrace();
                releasePlayer(false);
            }
        }, delayMs);
        return true;
    }

    /**
     * Confirms a live reconnect from actual playback-position movement, not the
     * isPlaying flag alone. Some HLS sources briefly report isPlaying=true while
     * the media position is still frozen at an unavailable segment.
     */
    private void startLiveStreamRecoveryProgressWatchdog(final long recoveryGeneration) {
        if (player == null || playerView == null) return;

        final long startedAtMs = android.os.SystemClock.elapsedRealtime();
        final long[] lastProgressAtMs = {startedAtMs};
        final long[] lastPositionMs = {player.getCurrentPosition()};
        final long[] stableProgressStartedAtMs = {C.TIME_UNSET};
        // The source is re-opened at the live edge. Do not leave the viewer
        // waiting 25 seconds before the next retry when the segment host is down.
        final long startupGraceMs = 12_000L;
        final long stallThresholdMs = 5_000L;
        final long requiredStableProgressMs = 3_000L;

        Runnable watchdog = new Runnable() {
            @Override
            public void run() {
                if (recoveryGeneration != liveStreamRecoveryGeneration
                        || liveStreamRecoveryWatchdogRunnable != this
                        || player == null || playerView == null
                        || isFinishing() || isDestroyed()
                        || !liveStreamRecoveryPending || !liveStreamRecoveryAttemptStarted) {
                    if (liveStreamRecoveryWatchdogRunnable == this) {
                        liveStreamRecoveryWatchdogRunnable = null;
                    }
                    return;
                }

                if (!player.getPlayWhenReady()) {
                    liveStreamRecoveryPending = false;
                    liveStreamRecoveryAttemptStarted = false;
                    liveStreamRecoveryWatchdogRunnable = null;
                    HlsDiagnostics.log("LIVE_STREAM_RECOVERY_WATCHDOG_CANCELLED reason=user_paused");
                    return;
                }

                final long nowMs = android.os.SystemClock.elapsedRealtime();
                final long positionMs = player.getCurrentPosition();
                final boolean isPlaying = player.isPlaying();

                if (positionMs > lastPositionMs[0]) {
                    lastPositionMs[0] = positionMs;
                    if (isPlaying) {
                        lastProgressAtMs[0] = nowMs;
                        if (stableProgressStartedAtMs[0] == C.TIME_UNSET) {
                            stableProgressStartedAtMs[0] = nowMs;
                        }
                    } else {
                        stableProgressStartedAtMs[0] = C.TIME_UNSET;
                    }
                } else if (positionMs < lastPositionMs[0]) {
                    // A sliding live window can rebase the displayed position.
                    // Rebaseline without treating that jump as playback progress.
                    lastPositionMs[0] = positionMs;
                    stableProgressStartedAtMs[0] = C.TIME_UNSET;
                } else if (!isPlaying) {
                    stableProgressStartedAtMs[0] = C.TIME_UNSET;
                }

                if (isPlaying && stableProgressStartedAtMs[0] != C.TIME_UNSET
                        && nowMs - stableProgressStartedAtMs[0] >= requiredStableProgressMs) {
                    liveStreamRecoveryPending = false;
                    liveStreamRecoveryAttemptStarted = false;
                    liveStreamRecoveryAttempts = 0L;
                    liveStreamRecoveryWatchdogRunnable = null;
                    HlsDiagnostics.log("LIVE_STREAM_RECOVERY_SUCCEEDED"
                            + " verifiedPositionProgressMs="
                            + (nowMs - stableProgressStartedAtMs[0])
                            + " positionMs=" + positionMs);
                    return;
                }

                final long noProgressMs = nowMs - lastProgressAtMs[0];
                final boolean startupTimedOut = nowMs - startedAtMs >= startupGraceMs
                        && noProgressMs >= stallThresholdMs;
                final boolean playbackStalled = stableProgressStartedAtMs[0] != C.TIME_UNSET
                        && noProgressMs >= stallThresholdMs;
                if (startupTimedOut || playbackStalled) {
                    HlsDiagnostics.log("LIVE_STREAM_RECOVERY_WATCHDOG_RETRY"
                            + " attempt=" + liveStreamRecoveryAttempts
                            + " reason=" + (playbackStalled ? "position_stalled" : "startup_no_progress")
                            + " playbackState=" + player.getPlaybackState()
                            + " isPlaying=" + isPlaying
                            + " positionMs=" + positionMs
                            + " noProgressMs=" + noProgressMs);
                    liveStreamRecoveryPending = false;
                    liveStreamRecoveryAttemptStarted = false;
                    liveStreamRecoveryWatchdogRunnable = null;
                    recoverLiveStream();
                    return;
                }

                playerView.postDelayed(this, 1_000L);
            }
        };

        liveStreamRecoveryWatchdogRunnable = watchdog;
        HlsDiagnostics.log("LIVE_STREAM_RECOVERY_PROGRESS_MONITOR_STARTED"
                + " attempt=" + liveStreamRecoveryAttempts
                + " startupGraceMs=" + startupGraceMs
                + " stallThresholdMs=" + stallThresholdMs
                + " requiredStableProgressMs=" + requiredStableProgressMs);
        playerView.postDelayed(watchdog, 1_000L);
    }

    private void enableRotation() {
        try {
            if (Settings.System.getInt(getContentResolver(), Settings.System.ACCELEROMETER_ROTATION) == 0) {
                Settings.System.putInt(getContentResolver(), Settings.System.ACCELEROMETER_ROTATION, 1);
                restoreOrientationLock = true;
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    boolean useMediaStore() {
        final int targetSdkVersion = getApplicationContext().getApplicationInfo().targetSdkVersion;
        return (isTvBox && Build.VERSION.SDK_INT >= 30 && targetSdkVersion >= 30 && mPrefs.fileAccess.equals("auto")) || mPrefs.fileAccess.equals("mediastore");
    }

    private void openFile(Uri pickerInitialUri) {
        if (useMediaStore()) {
            Intent intent = new Intent(this, MediaStoreChooserActivity.class);
            startActivityForResult(intent, REQUEST_CHOOSER_VIDEO_MEDIASTORE);
        } else if ((isTvBox && mPrefs.fileAccess.equals("auto")) || mPrefs.fileAccess.equals("legacy")) {
            Utils.alternativeChooser(this, pickerInitialUri, true);
        } else {
            enableRotation();

            if (pickerInitialUri == null || Utils.isSupportedNetworkUri(pickerInitialUri)) {
                pickerInitialUri = Utils.getMoviesFolderUri();
            }

            final Intent intent = createBaseFileIntent(Intent.ACTION_OPEN_DOCUMENT, pickerInitialUri);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("video/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, Utils.supportedMimeTypesVideo);

            if (Build.VERSION.SDK_INT < 30) {
                final ComponentName systemComponentName = Utils.getSystemComponent(this, intent);
                if (systemComponentName != null) {
                    intent.setComponent(systemComponentName);
                }
            }

            safelyStartActivityForResult(intent, REQUEST_CHOOSER_VIDEO);
        }
    }

    private void loadSubtitleFile(Uri pickerInitialUri) {
        Toast.makeText(PlayerActivity.this, R.string.open_subtitles, Toast.LENGTH_SHORT).show();
        final int targetSdkVersion = getApplicationContext().getApplicationInfo().targetSdkVersion;
        if ((isTvBox && Build.VERSION.SDK_INT >= 30 && targetSdkVersion >= 30 && mPrefs.fileAccess.equals("auto")) || mPrefs.fileAccess.equals("mediastore")) {
            Intent intent = new Intent(this, MediaStoreChooserActivity.class);
            intent.putExtra(MediaStoreChooserActivity.SUBTITLES, true);
            startActivityForResult(intent, REQUEST_CHOOSER_SUBTITLE_MEDIASTORE);
        } else if ((isTvBox && mPrefs.fileAccess.equals("auto")) || mPrefs.fileAccess.equals("legacy")) {
            Utils.alternativeChooser(this, pickerInitialUri, false);
        } else {
            enableRotation();

            final Intent intent = createBaseFileIntent(Intent.ACTION_OPEN_DOCUMENT, pickerInitialUri);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");

            final String[] supportedMimeTypes = {
                    MimeTypes.APPLICATION_SUBRIP,
                    MimeTypes.TEXT_SSA,
                    MimeTypes.TEXT_VTT,
                    MimeTypes.APPLICATION_TTML,
                    "text/*",
                    "application/octet-stream"
            };
            intent.putExtra(Intent.EXTRA_MIME_TYPES, supportedMimeTypes);

            if (Build.VERSION.SDK_INT < 30) {
                final ComponentName systemComponentName = Utils.getSystemComponent(this, intent);
                if (systemComponentName != null) {
                    intent.setComponent(systemComponentName);
                }
            }

            safelyStartActivityForResult(intent, REQUEST_CHOOSER_SUBTITLE);
        }
    }

    private void requestDirectoryAccess() {
        enableRotation();
        final Intent intent = createBaseFileIntent(Intent.ACTION_OPEN_DOCUMENT_TREE, Utils.getMoviesFolderUri());
        safelyStartActivityForResult(intent, REQUEST_CHOOSER_SCOPE_DIR);
    }

    private Intent createBaseFileIntent(final String action, final Uri initialUri) {
        final Intent intent = new Intent(action);

        // http://stackoverflow.com/a/31334967/1615876
        intent.putExtra("android.content.extra.SHOW_ADVANCED", true);

        if (Build.VERSION.SDK_INT >= 26 && initialUri != null) {
            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initialUri);
        }

        return intent;
    }

    void safelyStartActivityForResult(final Intent intent, final int code) {
        if (intent.resolveActivity(getPackageManager()) == null)
            showSnack(getText(R.string.error_files_missing).toString(), intent.toString());
        else
            startActivityForResult(intent, code);
    }

    private TrackGroup getTrackGroupFromFormatId(int trackType, String id) {
        if ((id == null && trackType == C.TRACK_TYPE_AUDIO ) || player == null) {
            return null;
        }
        for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
            if (group.getType() == trackType) {
                final TrackGroup trackGroup = group.getMediaTrackGroup();
                final Format format = trackGroup.getFormat(0);
                if (Objects.equals(id, format.id)) {
                    return trackGroup;
                }
            }
        }
        return null;
    }

    public void setSelectedTracks(final String subtitleId, final String audioId) {
        if ("#none".equals(subtitleId)) {
            if (trackSelector == null) {
                return;
            }
            trackSelector.setParameters(trackSelector.buildUponParameters().setDisabledTextTrackSelectionFlags(C.SELECTION_FLAG_DEFAULT | C.SELECTION_FLAG_FORCED));
        }

        TrackGroup subtitleGroup = getTrackGroupFromFormatId(C.TRACK_TYPE_TEXT, subtitleId);
        TrackGroup audioGroup = getTrackGroupFromFormatId(C.TRACK_TYPE_AUDIO, audioId);

        TrackSelectionParameters.Builder overridesBuilder = new TrackSelectionParameters.Builder(this);
        TrackSelectionOverride trackSelectionOverride = null;
        final List<Integer> tracks = new ArrayList<>(); tracks.add(0);
        if (subtitleGroup != null) {
            trackSelectionOverride = new TrackSelectionOverride(subtitleGroup, tracks);
            overridesBuilder.addOverride(trackSelectionOverride);
        }
        if (audioGroup != null) {
            trackSelectionOverride = new TrackSelectionOverride(audioGroup, tracks);
            overridesBuilder.addOverride(trackSelectionOverride);
        }

        if (player != null) {
            TrackSelectionParameters.Builder trackSelectionParametersBuilder = player.getTrackSelectionParameters().buildUpon();
            if (trackSelectionOverride != null) {
                trackSelectionParametersBuilder.setOverrideForType(trackSelectionOverride);
            }
            player.setTrackSelectionParameters(trackSelectionParametersBuilder.build());
        }
    }

    private boolean hasOverrideType(final int trackType) {
        TrackSelectionParameters trackSelectionParameters = player.getTrackSelectionParameters();
        for (TrackSelectionOverride override : trackSelectionParameters.overrides.values()) {
            if (override.getType() == trackType)
                return true;
        }
        return false;
    }

    public String getSelectedTrack(final int trackType) {
        if (player == null) {
            return null;
        }
        Tracks tracks = player.getCurrentTracks();

        // Disabled (e.g. selected subtitle "None" - different than default)
        if (!tracks.isTypeSelected(trackType)) {
            return "#none";
        }

        // Audio track set to "Auto"
        if (trackType == C.TRACK_TYPE_AUDIO) {
            if (!hasOverrideType(C.TRACK_TYPE_AUDIO)) {
                return null;
            }
        }

        for (Tracks.Group group : tracks.getGroups()) {
            if (group.isSelected() && group.getType() == trackType) {
                Format format = group.getMediaTrackGroup().getFormat(0);
                return format.id;
            }
        }

        return null;
    }

    void setSubtitleTextSize() {
        setSubtitleTextSize(getResources().getConfiguration().orientation);
    }

    void setSubtitleTextSize(final int orientation) {
        // Tweak text size as fraction size doesn't work well in portrait
        final SubtitleView subtitleView = playerView.getSubtitleView();
        if (subtitleView != null) {
            final float size;
            if (orientation == Configuration.ORIENTATION_LANDSCAPE) {
                size = SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * subtitlesScale;
            } else {
                DisplayMetrics metrics = getResources().getDisplayMetrics();
                float ratio = ((float)metrics.heightPixels / (float)metrics.widthPixels);
                if (ratio < 1)
                    ratio = 1 / ratio;
                size = SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * subtitlesScale / ratio;
            }

            subtitleView.setFractionalTextSize(size);
        }
    }

    void updateSubtitleViewMargin() {
        if (player == null) {
            return;
        }

        updateSubtitleViewMargin(player.getVideoFormat());
    }

    // Set margins to fix PGS aspect as subtitle view is outside of content frame
    void updateSubtitleViewMargin(Format format) {
        if (format == null) {
            return;
        }

        final Rational aspectVideo = Utils.getRational(format);
        final DisplayMetrics metrics = getResources().getDisplayMetrics();
        final Rational aspectDisplay = new Rational(metrics.widthPixels, metrics.heightPixels);

        int marginHorizontal = 0;
        int marginVertical = 0;

        if (getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE) {
            if (aspectDisplay.floatValue() > aspectVideo.floatValue()) {
                // Left & right bars
                int videoWidth = metrics.heightPixels / aspectVideo.getDenominator() * aspectVideo.getNumerator();
                marginHorizontal = (metrics.widthPixels - videoWidth) / 2;
            }
        }

        Utils.setViewParams(playerView.getSubtitleView(), 0, 0, 0, 0,
                marginHorizontal, marginVertical, marginHorizontal, marginVertical);
    }

    void setSubtitleTextSizePiP() {
        final SubtitleView subtitleView = playerView.getSubtitleView();
        if (subtitleView != null)
            subtitleView.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * 2);
    }

    @TargetApi(26)
    boolean updatePictureInPictureActions(final int iconId, final int resTitle, final int controlType, final int requestCode) {
        try {
            final ArrayList<RemoteAction> actions = new ArrayList<>();
            final PendingIntent intent = PendingIntent.getBroadcast(PlayerActivity.this, requestCode,
                    new Intent(ACTION_MEDIA_CONTROL).putExtra(EXTRA_CONTROL_TYPE, controlType), PendingIntent.FLAG_IMMUTABLE);
            final Icon icon = Icon.createWithResource(PlayerActivity.this, iconId);
            final String title = getString(resTitle);
            actions.add(new RemoteAction(icon, title, title, intent));
            ((PictureInPictureParams.Builder) mPictureInPictureParamsBuilder).setActions(actions);
            setPictureInPictureParams(((PictureInPictureParams.Builder) mPictureInPictureParamsBuilder).build());
            return true;
        } catch (IllegalStateException e) {
            // On Samsung devices with Talkback active:
            // Caused by: java.lang.IllegalStateException: setPictureInPictureParams: Device doesn't support picture-in-picture mode.
            e.printStackTrace();
        }
        return false;
    }

    @RequiresApi(api = Build.VERSION_CODES.N)
    private boolean isInPip() {
        if (!Utils.isPiPSupported(this))
            return false;
        return isInPictureInPictureMode();
    }

    @RequiresApi(api = Build.VERSION_CODES.N)
    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);

        if (!isInPip()) {
            setSubtitleTextSize(newConfig.orientation);
        }
        updateSubtitleViewMargin();

        updateButtonRotation();
    }

    void showError(ExoPlaybackException error) {
        final String errorGeneral = error.getLocalizedMessage();
        String errorDetailed;

        switch (error.type) {
            case ExoPlaybackException.TYPE_SOURCE:
                errorDetailed = error.getSourceException().getLocalizedMessage();
                break;
            case ExoPlaybackException.TYPE_RENDERER:
                errorDetailed = error.getRendererException().getLocalizedMessage();
                break;
            case ExoPlaybackException.TYPE_UNEXPECTED:
                errorDetailed = error.getUnexpectedException().getLocalizedMessage();
                break;
            case ExoPlaybackException.TYPE_REMOTE:
            default:
                errorDetailed = errorGeneral;
                break;
        }

        showSnack(errorGeneral, errorDetailed);
    }

    void showSnack(final String textPrimary, final String textSecondary) {
        snackbar = Snackbar.make(coordinatorLayout, textPrimary, Snackbar.LENGTH_LONG);
        if (textSecondary != null) {
            snackbar.setAction(R.string.error_details, v -> {
                final AlertDialog.Builder builder = new AlertDialog.Builder(PlayerActivity.this);
                builder.setMessage(textSecondary);
                builder.setPositiveButton(android.R.string.ok, (dialogInterface, i) -> dialogInterface.dismiss());
                final AlertDialog dialog = builder.create();
                dialog.show();
            });
        }
        snackbar.setAnchorView(R.id.exo_bottom_bar);
        snackbar.show();
    }

    void reportScrubbing(long position) {
        final long diff = position - scrubbingStart;
        if (Math.abs(diff) > 1000) {
            scrubbingNoticeable = true;
        }
        if (scrubbingNoticeable) {
            playerView.clearIcon();
            playerView.setCustomErrorMessage(Utils.formatMilisSign(diff));
        }
        if (frameRendered) {
            frameRendered = false;
            if (player != null) {
                SeekAwareLoadControl activeSeekLoadControl = getActiveHlsSeekLoadControl();
                if (activeSeekLoadControl != null) {
                    activeSeekLoadControl.onSeekRequested(position);
                }
                player.seekTo(position);
            }
        }
    }

    void updateSubtitleStyle(final Context context) {
        final CaptioningManager captioningManager = (CaptioningManager) getSystemService(Context.CAPTIONING_SERVICE);
        final SubtitleView subtitleView = playerView.getSubtitleView();
        final boolean isTablet = Utils.isTablet(context);
        subtitlesScale = SubtitleUtils.normalizeFontScale(captioningManager.getFontScale(), isTvBox || isTablet);
        if (subtitleView != null) {
            final CaptioningManager.CaptionStyle userStyle = captioningManager.getUserStyle();
            final CaptionStyleCompat userStyleCompat = CaptionStyleCompat.createFromCaptionStyle(userStyle);
            final CaptionStyleCompat captionStyle = new CaptionStyleCompat(
                    userStyle.hasForegroundColor() ? userStyleCompat.foregroundColor : Color.WHITE,
                    userStyle.hasBackgroundColor() ? userStyleCompat.backgroundColor : Color.TRANSPARENT,
                    userStyle.hasWindowColor() ? userStyleCompat.windowColor : Color.TRANSPARENT,
                    userStyle.hasEdgeType() ? userStyleCompat.edgeType : CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                    userStyle.hasEdgeColor() ? userStyleCompat.edgeColor : Color.BLACK,
                    Typeface.create(userStyleCompat.typeface != null ? userStyleCompat.typeface : Typeface.DEFAULT,
                            mPrefs.subtitleStyleBold ? Typeface.BOLD : Typeface.NORMAL));
            subtitleView.setStyle(captionStyle);
            subtitleView.setApplyEmbeddedStyles(mPrefs.subtitleStyleEmbedded);
            subtitleView.setBottomPaddingFraction(SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION * 2f / 3f);
        }
        setSubtitleTextSize();
    }

    void searchSubtitles() {
        if (mPrefs.mediaUri == null)
            return;

        if (Utils.isSupportedNetworkUri(mPrefs.mediaUri) && Utils.isProgressiveContainerUri(mPrefs.mediaUri)) {
            SubtitleUtils.clearCache(this);
            if (SubtitleFinder.isUriCompatible(mPrefs.mediaUri)) {
                subtitleFinder = new SubtitleFinder(PlayerActivity.this, mPrefs.mediaUri);
                subtitleFinder.start();
            }
            return;
        }

        if (mPrefs.scopeUri != null || isTvBox) {
            DocumentFile video = null;
            File videoRaw = null;
            final String scheme = mPrefs.mediaUri.getScheme();

            if (mPrefs.scopeUri != null) {
                if ("com.android.externalstorage.documents".equals(mPrefs.mediaUri.getHost()) ||
                        "org.courville.nova.provider".equals(mPrefs.mediaUri.getHost())) {
                    // Fast search based on path in uri
                    video = SubtitleUtils.findUriInScope(this, mPrefs.scopeUri, mPrefs.mediaUri);
                } else {
                    // Slow search based on matching metadata, no path in uri
                    // Provider "com.android.providers.media.documents" when using "Videos" tab in file picker
                    DocumentFile fileScope = DocumentFile.fromTreeUri(this, mPrefs.scopeUri);
                    DocumentFile fileMedia = DocumentFile.fromSingleUri(this, mPrefs.mediaUri);
                    video = SubtitleUtils.findDocInScope(fileScope, fileMedia);
                }
            } else if (ContentResolver.SCHEME_FILE.equals(scheme)) {
                videoRaw = new File(mPrefs.mediaUri.getSchemeSpecificPart());
                video = DocumentFile.fromFile(videoRaw);
            }

            if (video != null) {
                DocumentFile subtitle = null;
                if (mPrefs.scopeUri != null) {
                    subtitle = SubtitleUtils.findSubtitle(video);
                } else if (ContentResolver.SCHEME_FILE.equals(scheme)) {
                    File parentRaw = videoRaw.getParentFile();
                    DocumentFile dir = DocumentFile.fromFile(parentRaw);
                    subtitle = SubtitleUtils.findSubtitle(video, dir);
                }

                if (subtitle != null) {
                    handleSubtitles(subtitle.getUri());
                }
            }
        }
    }

    Uri findNext() {
        // TODO: Unify with searchSubtitles()
        if (mPrefs.scopeUri != null || isTvBox) {
            DocumentFile video = null;
            File videoRaw = null;

            if (!isTvBox && mPrefs.scopeUri != null) {
                if ("com.android.externalstorage.documents".equals(mPrefs.mediaUri.getHost())) {
                    // Fast search based on path in uri
                    video = SubtitleUtils.findUriInScope(this, mPrefs.scopeUri, mPrefs.mediaUri);
                } else {
                    // Slow search based on matching metadata, no path in uri
                    // Provider "com.android.providers.media.documents" when using "Videos" tab in file picker
                    DocumentFile fileScope = DocumentFile.fromTreeUri(this, mPrefs.scopeUri);
                    DocumentFile fileMedia = DocumentFile.fromSingleUri(this, mPrefs.mediaUri);
                    video = SubtitleUtils.findDocInScope(fileScope, fileMedia);
                }
            } else if (isTvBox) {
                videoRaw = new File(mPrefs.mediaUri.getSchemeSpecificPart());
                video = DocumentFile.fromFile(videoRaw);
            }

            if (video != null) {
                DocumentFile next;
                if (!isTvBox) {
                    next = SubtitleUtils.findNext(video);
                } else {
                    File parentRaw = videoRaw.getParentFile();
                    DocumentFile dir = DocumentFile.fromFile(parentRaw);
                    next = SubtitleUtils.findNext(video, dir);
                }
                if (next != null) {
                    return next.getUri();
                }
            }
        }
        return null;
    }

    void askForScope(boolean loadSubtitlesOnCancel, boolean skipToNextOnCancel) {
        final AlertDialog.Builder builder = new AlertDialog.Builder(PlayerActivity.this);
        builder.setMessage(String.format(getString(R.string.request_scope), getString(R.string.app_name)));
        builder.setPositiveButton(android.R.string.ok, (dialogInterface, i) -> requestDirectoryAccess()
        );
        builder.setNegativeButton(android.R.string.cancel, (dialog, which) -> {
            mPrefs.markScopeAsked();
            if (loadSubtitlesOnCancel) {
                loadSubtitleFile(mPrefs.mediaUri);
            }
            if (skipToNextOnCancel) {
                nextUri = findNext();
                if (nextUri != null) {
                    skipToNext();
                }
            }
        });
        final AlertDialog dialog = builder.create();
        dialog.show();
    }

    void resetHideCallbacks() {
        if (haveMedia && player != null && player.isPlaying()) {
            // Keep controller UI visible - alternative to resetHideCallbacks()
            playerView.setControllerShowTimeoutMs(PlayerActivity.CONTROLLER_TIMEOUT);
        }
    }

    private void updateLoading(final boolean enableLoading) {
        // Once catch-up playback has produced a picture, keep that picture visible
        // during automatic HLS recovery instead of covering it with the loading UI.
        final boolean preserveCatchupFrame = enableLoading
                && catchupHlsPlayback && catchupHasPlayed;
        if (enableLoading && !preserveCatchupFrame) {
            exoPlayPause.setVisibility(View.GONE);
            loadingProgressBar.setVisibility(View.VISIBLE);
        } else {
            loadingProgressBar.setVisibility(View.GONE);
            exoPlayPause.setVisibility(View.VISIBLE);
            if (preserveCatchupFrame) {
                HlsDiagnostics.log("CATCHUP_RECOVERY_LAST_FRAME_VISIBLE");
            }
            if (focusPlay) {
                focusPlay = false;
                exoPlayPause.requestFocus();
            }
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    @Override
    protected void onUserLeaveHint() {
        if (mPrefs!= null && mPrefs.autoPiP && player != null && player.isPlaying() && Utils.isPiPSupported(this))
            enterPiP();
        else
            super.onUserLeaveHint();
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    private void enterPiP() {
        final AppOpsManager appOpsManager = (AppOpsManager) getSystemService(Context.APP_OPS_SERVICE);
        if (AppOpsManager.MODE_ALLOWED != appOpsManager.checkOpNoThrow(AppOpsManager.OPSTR_PICTURE_IN_PICTURE, android.os.Process.myUid(), getPackageName())) {
            final Intent intent = new Intent("android.settings.PICTURE_IN_PICTURE_SETTINGS", Uri.fromParts("package", getPackageName(), null));
            if (intent.resolveActivity(getPackageManager()) != null) {
                startActivity(intent);
            }
            return;
        }

        if (player == null) {
            return;
        }

        playerView.setControllerAutoShow(false);
        playerView.hideController();

        final Format format = player.getVideoFormat();

        if (format != null) {
            // https://github.com/google/ExoPlayer/issues/8611
            // TODO: Test/disable on Android 11+
            final View videoSurfaceView = playerView.getVideoSurfaceView();
            if (videoSurfaceView instanceof SurfaceView) {
                ((SurfaceView)videoSurfaceView).getHolder().setFixedSize(format.width, format.height);
            }

            Rational rational = Utils.getRational(format);
            if (Build.VERSION.SDK_INT >= 33 &&
                    getPackageManager().hasSystemFeature(FEATURE_EXPANDED_PICTURE_IN_PICTURE) &&
                    (rational.floatValue() > rationalLimitWide.floatValue() || rational.floatValue() < rationalLimitTall.floatValue())) {
                ((PictureInPictureParams.Builder)mPictureInPictureParamsBuilder).setExpandedAspectRatio(rational);
            }
            if (rational.floatValue() > rationalLimitWide.floatValue())
                rational = rationalLimitWide;
            else if (rational.floatValue() < rationalLimitTall.floatValue())
                rational = rationalLimitTall;

            ((PictureInPictureParams.Builder)mPictureInPictureParamsBuilder).setAspectRatio(rational);
        }
        enterPictureInPictureMode(((PictureInPictureParams.Builder)mPictureInPictureParamsBuilder).build());
    }

    void setEndControlsVisible(boolean visible) {
        final int deleteVisible = (visible && haveMedia && Utils.isDeletable(this, mPrefs.mediaUri)) ? View.VISIBLE : View.INVISIBLE;
        final int nextVisible = (visible && haveMedia && (nextUri != null || (mPrefs.askScope && !isTvBox))) ? View.VISIBLE : View.INVISIBLE;
        findViewById(R.id.delete).setVisibility(deleteVisible);
        findViewById(R.id.next).setVisibility(nextVisible);
    }

    void askDeleteMedia() {
        final AlertDialog.Builder builder = new AlertDialog.Builder(PlayerActivity.this);
        builder.setMessage(getString(R.string.delete_query));
        builder.setPositiveButton(R.string.delete_confirmation, (dialogInterface, i) -> {
            releasePlayer();
            deleteMedia();
            if (nextUri == null) {
                haveMedia = false;
                setEndControlsVisible(false);
                playerView.setControllerShowTimeoutMs(-1);
            } else {
                skipToNext();
            }
        });
        builder.setNegativeButton(android.R.string.cancel, (dialog, which) -> {});
        final AlertDialog dialog = builder.create();
        dialog.show();
    }

    void deleteMedia() {
        try {
            if (ContentResolver.SCHEME_CONTENT.equals(mPrefs.mediaUri.getScheme())) {
                DocumentsContract.deleteDocument(getContentResolver(), mPrefs.mediaUri);
            } else if (ContentResolver.SCHEME_FILE.equals(mPrefs.mediaUri.getScheme())) {
                final File file = new File(mPrefs.mediaUri.getSchemeSpecificPart());
                if (file.canWrite()) {
                    file.delete();
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void dispatchPlayPause() {
        if (player == null)
            return;

        @Player.State int state = player.getPlaybackState();
        if (state == Player.STATE_IDLE || state == Player.STATE_ENDED || !player.getPlayWhenReady()) {
            shortControllerTimeout = true;
            androidx.media3.common.util.Util.handlePlayButtonAction(player);
        } else {
            androidx.media3.common.util.Util.handlePauseButtonAction(player);
        }
    }

    void skipToNext() {
        if (nextUri != null) {
            releasePlayer();
            mPrefs.updateMedia(this, nextUri, null);
            searchSubtitles();
            initializePlayer();
        }
    }

    void notifyAudioSessionUpdate(final boolean active) {
        final Intent intent = new Intent(active ? AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION
                : AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION);
        intent.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, player.getAudioSessionId());
        intent.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, getPackageName());
        if (active) {
            intent.putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MOVIE);
        }
        try {
            sendBroadcast(intent);
        } catch (SecurityException e) {
            e.printStackTrace();
        }
    }

    void updateButtons(final boolean enable) {
        if (buttonPiP != null) {
            Utils.setButtonEnabled(this, buttonPiP, enable);
        }
        Utils.setButtonEnabled(this, buttonAspectRatio, enable);
        if (isTvBox) {
            Utils.setButtonEnabled(this, exoSettings, true);
        } else {
            Utils.setButtonEnabled(this, exoSettings, enable);
        }
    }

    private void scaleStart() {
        isScaling = true;
        if (playerView.getResizeMode() != AspectRatioFrameLayout.RESIZE_MODE_ZOOM) {
            playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_ZOOM);
        }
        scaleFactor = playerView.getVideoSurfaceView().getScaleX();
        playerView.removeCallbacks(playerView.textClearRunnable);
        playerView.clearIcon();
        playerView.setCustomErrorMessage((int)(scaleFactor * 100) + "%");
        playerView.hideController();
        isScaleStarting = true;
    }

    private void scale(boolean up) {
        if (up) {
            scaleFactor += 0.01;
        } else {
            scaleFactor -= 0.01;
        }
        scaleFactor = Utils.normalizeScaleFactor(scaleFactor, playerView.getScaleFit());
        playerView.setScale(scaleFactor);
        playerView.setCustomErrorMessage((int)(scaleFactor * 100) + "%");
    }

    private void scaleEnd() {
        isScaling = false;
        playerView.postDelayed(playerView.textClearRunnable, 200);
        if (player != null && !player.isPlaying()) {
            playerView.showController();
        }
        if (Math.abs(playerView.getScaleFit() - scaleFactor) < 0.01 / 2) {
            playerView.setScale(1.f);
            playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        }
        updatebuttonAspectRatioIcon();
    }

    private void updatebuttonAspectRatioIcon() {
        if (playerView.getResizeMode() == AspectRatioFrameLayout.RESIZE_MODE_ZOOM) {
            buttonAspectRatio.setImageResource(R.drawable.ic_fit_screen_24dp);
        } else {
            buttonAspectRatio.setImageResource(R.drawable.ic_aspect_ratio_24dp);
        }
    }

    private void updateButtonRotation() {
        boolean portrait = getResources().getConfiguration().orientation == Configuration.ORIENTATION_PORTRAIT;
        boolean auto = false;
        try {
            auto = Settings.System.getInt(getContentResolver(), Settings.System.ACCELEROMETER_ROTATION) == 1;
        } catch (Settings.SettingNotFoundException e) {
            e.printStackTrace();
        }

        if (mPrefs.orientation == Utils.Orientation.VIDEO) {
            if (auto) {
                buttonRotation.setImageResource(R.drawable.ic_screen_lock_rotation_24dp);
            } else if (portrait) {
                buttonRotation.setImageResource(R.drawable.ic_screen_lock_portrait_24dp);
            } else {
                buttonRotation.setImageResource(R.drawable.ic_screen_lock_landscape_24dp);
            }
        } else {
            if (auto) {
                buttonRotation.setImageResource(R.drawable.ic_screen_rotation_24dp);
            } else if (portrait) {
                buttonRotation.setImageResource(R.drawable.ic_screen_portrait_24dp);
            } else {
                buttonRotation.setImageResource(R.drawable.ic_screen_landscape_24dp);
            }
        }
    }
}