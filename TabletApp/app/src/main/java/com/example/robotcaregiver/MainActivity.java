package com.example.robotcaregiver;

import static android.view.View.GONE;
import static android.view.View.VISIBLE;

import android.Manifest;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.text.method.ScrollingMovementMethod;
import android.util.Base64;
import android.util.Log;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.media3.common.MediaItem;
import androidx.media3.common.util.NonNullApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.PlayerView;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.vosk.LibVosk;
import org.vosk.LogLevel;
import org.vosk.Model;
import org.vosk.Recognizer;
import org.vosk.android.RecognitionListener;
import org.vosk.android.SpeechService;
import org.vosk.android.StorageService;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class MainActivity extends AppCompatActivity
        implements RecognitionListener, KitMessages.Listener {

    private static final boolean DEBUGGING = false;
    private static final String PREFS = "robot_caregiver_settings";
    public static final String SPEAK_MODE = "speakMode";

    private static final String TAG = "RobotCaregiverVoiceControl";
    private static final String MODEL_ASSET_DIR = "model-en-us";
    private static final float SAMPLE_RATE = 16000.0f;

    // Vosk listens for these
    private static final String[] WAKE_VARIANTS = {
            "hey robot", "hey robert", "hey rob it", "a robot", "hey robo"
    };

    // Saying one of these ends a command right away (if using system in a noisy room?)
    private static final String[] STOP_PHRASES = { normalize("I'm finished"), normalize("I am finished") };
    private static final Set<String> DONE_PHRASES = new HashSet<>(Arrays.asList("shutdown", "shut down"));
    private static final float MIN_WORD_CONF = 0.8f;
    private static final Set<String> FILLER = new HashSet<>(Arrays.asList("the", "a", "uh", "um", "huh", "hm", "oh", "ah", "mm"));
    private static StringBuilder commandBuffer = new StringBuilder();
    private String lastPartial = "";

    private static final long COMMAND_TIMEOUT_MS = 8000;
    private static final long SILENCE_TIMEOUT_MS = 2000;
    // if Google never reports the end of speech, send anyway after this many ms
    private static final long MAX_SPEAKING_MS = 15000;
    private enum Mode { LOADING, WAKE, COMMAND, OFF }
    private static final int VIEW_TYPE_YOU = 1;
    private static final int VIEW_TYPE_ROBOT = 2;
    private static final int VIEW_TYPE_PHONE = 3;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Model model;
    private Recognizer wakeRecognizer;          // Vosk recognizer
    private SpeechService speechService;        // Vosk mic, null while Google has the mic
    private SpeechRecognizer commandRecognizer; // Google/Android recognizer for the commands
    private String pendingPartial = "";         // partial text not yet finalized
    private boolean userSpeaking = false;       // heard speech start
    private long lastHeardAt = 0;               // ms of the last speech start
    @Nullable private Runnable commandRestartTask;  // the pending Google restart
    private boolean recreateCommandRecognizer = false;
    private int clientErrors = 0;                // num ERROR_CLIENT (code 5) in a row
    private static final int MAX_CLIENT_ERRORS = 3;
    private static final long RESTART_AFTER_RESULT_MS = 150;

    // one continuous Google session per command, ended by a
    // 2 s silence, so there are no restarts between sentences.
    private boolean segmentedSession = false;       // the current session is segmented
    private boolean segmentedUnsupported = false;   // the recognizer can't run one continuous Google session per command; use the restart loop
    private boolean sessionStarted = false;
    private Mode mode = Mode.LOADING;
    private boolean speakMode = false;
    private SharedPreferences prefs;
    private Runnable commandTimeoutTask;

    private static final String ERROR_PREFIX = "error:";
    private TextToSpeech tts;
    private boolean ttsReady = false;
    private final List<String> heldSpeech = new ArrayList<>();
    private int utteranceSeq = 0;


    private RecyclerView recyclerView;
    private ChatAdapter chatAdapter;
    private List<ChatMessage> messageList;
    private Button startStopButton;
    private ImageButton speakButton;
    private LinearLayout layoutChatInput;
    private EditText messageBox;
    private ImageButton sendMessage;
    private WebView frameView;
    private ImageButton settingsButton;
    private ImageButton robotButton;
    private Button connectButton;
    private Button doneButton;

    private KitLink kit;
    private AppSettings settings;
    private ActivityResultLauncher<Intent> settingsLauncher;
    private ActivityResultLauncher<String[]> permissionLauncher;

    // "<transport>:<address>" of the current/last connection, so Settings changes can reconnect
    private String connectedTarget;
    private static final int KIT_PORT = 9100;
    private static final long CONNECT_TIMEOUT = 30000;
    private CountDownTimer connectTimer;



    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        messageList     = new ArrayList<>();
        recyclerView    = findViewById(R.id.recycler_chat);
        startStopButton = findViewById(R.id.startStopButton);
        speakButton     = findViewById(R.id.speakMode);
        layoutChatInput = findViewById(R.id.layout_chat_input);
        messageBox      = findViewById(R.id.et_message_box);
        sendMessage     = findViewById(R.id.btn_send_message);
        settingsButton  = findViewById(R.id.settingsButton);
        robotButton     = findViewById(R.id.robotButton);
        connectButton   = findViewById(R.id.connectButton);
        doneButton      = findViewById(R.id.doneButton);
        frameView       = findViewById(R.id.frameView);

        WebSettings webSettings = frameView.getSettings();
        webSettings.setJavaScriptEnabled(true);
        webSettings.setLoadWithOverviewMode(true);
        webSettings.setUseWideViewPort(true);
        webSettings.setAllowFileAccess(true);
        webSettings.setAllowContentAccess(true);
        webSettings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        frameView.setWebViewClient(new WebViewClient());

        LinearLayoutManager layoutManager = new LinearLayoutManager(this);
        layoutManager.setStackFromEnd(true);
        recyclerView.setLayoutManager(layoutManager);
        chatAdapter = new ChatAdapter(messageList);
        recyclerView.setAdapter(chatAdapter);

        settings = new AppSettings(this);

        LibVosk.setLogLevel(LogLevel.WARNINGS);

        tts = new TextToSpeech(this, status -> {
            if (status != TextToSpeech.SUCCESS) {
                addStatus("Text-to-speech is unavailable \u2014 robot replies won't be read aloud.", VIEW_TYPE_PHONE);
                return;
            }
            int lang = tts.setLanguage(Locale.US);
            if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED) {
                addStatus("No English text-to-speech voice installed \u2014 robot replies won't be read aloud.", VIEW_TYPE_PHONE);
                return;
            }
            ttsReady = true;
            flushHeldSpeech();
        });

        findSpeakMode();

        settingsLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> onSettingsClosed());

        KitMessages.addListener(this);

        permissionLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestMultiplePermissions(),
                granted -> {
                    if(speakMode){
                        if (hasMicPermission()) {
                            loadModel();
                        } else {
                            addStatus("Microphone permission denied — voice control is off.", VIEW_TYPE_PHONE);
                            mode = Mode.OFF;
                            updateVoiceUi();
                        }
                    }

                });

        startStopButton.setOnClickListener(v -> {
            if(speakMode){
                if (mode == Mode.COMMAND) {
                    endCommandMode();
                } else if (mode == Mode.WAKE) {
                    beginCommandMode();   // manual trigger, skips the wake phrase
                }
            }

            else{
                //pull up keyboard w/ message box and send button
                layoutChatInput.setVisibility(View.VISIBLE);

                messageBox.requestFocus();
                InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.showSoftInput(messageBox, InputMethodManager.SHOW_IMPLICIT);
                }
            }

        });

        sendMessage.setOnClickListener(v -> {submitMessage();});
        messageBox.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                submitMessage();
                return true;
            }
            return false;
        });

        speakButton.setOnClickListener(v -> {
            speakMode = !speakMode;
            prefs.edit().putBoolean(SPEAK_MODE, speakMode).apply();
            updateVoiceUi();
            if(!speakMode) stopRecognition();
            else startRecognition();
        });

        settingsButton.setOnClickListener(v ->
                settingsLauncher.launch(new Intent(this, SettingsActivity.class)));
        connectButton.setOnClickListener(v -> connectToKit());
        doneButton.setOnClickListener(v -> stopRobot());
        robotButton.setOnClickListener(v ->
                startActivity(new Intent(this, RobotActivity.class)));

        frameView.setVisibility((!settings.isBle() & !settings.isBluetooth()) ? VISIBLE : GONE);

        setConnectedUi(false);

        String instruction = "Say \u201CHey Robot, Connect\u201D.";
        if (!speakMode) instruction = "Press Connect, then Start to begin typing.";
        addStatus("Not connected to kit! " + instruction, VIEW_TYPE_PHONE);

        updateVoiceUi();
        requestRuntimePermissions();
    }

    private void submitMessage() {
        String messageText = messageBox.getText().toString().trim();

        if (!messageText.isEmpty()) {

            handleCommand(messageText);
            messageBox.setText("");
            layoutChatInput.setVisibility(View.GONE);

            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.hideSoftInputFromWindow(messageBox.getWindowToken(), 0);
            }
        } else {
            Toast.makeText(this, "Cannot send an empty message", Toast.LENGTH_SHORT).show();
        }
    }

    private void findSpeakMode(){

        this.prefs = this.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);

        speakMode = prefs.getBoolean(SPEAK_MODE, false);


    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopRecognition();
        if (tts != null) {
            tts.stop();
            tts.shutdown();
            tts = null;
        }
        if (commandRecognizer != null) {
            commandRecognizer.destroy();
            commandRecognizer = null;
        }
        if (wakeRecognizer != null) {
            wakeRecognizer.close();
            wakeRecognizer = null;
        }
        if (model != null) {
            model.close();
            model = null;
        }
        cancelConnectCountdown();
        KitMessages.removeListener(this);
        KitMessages.setLink(null);
        if (kit != null) kit.disconnect();
    }

    private void loadModel() {
        mode = Mode.LOADING;
        updateVoiceUi();
        if(DEBUGGING) addStatus("Loading speech model\u2026", VIEW_TYPE_PHONE);

        StorageService.unpack(this, MODEL_ASSET_DIR, "model",
            loadedModel -> {
                model = loadedModel;
                if(DEBUGGING) addStatus("Speech model ready.", VIEW_TYPE_PHONE);
                startRecognition();
            },
            exception -> {
                addStatus("Could not load speech model: " + exception.getMessage(), VIEW_TYPE_PHONE);
                addStatus("Check that assets/" + MODEL_ASSET_DIR
                        + " holds the unzipped model (am/, conf/, graph/\u2026).", VIEW_TYPE_PHONE);
                mode = Mode.OFF;
                updateVoiceUi();
            });
    }

    private void startRecognition() {
        if (mode == Mode.WAKE || mode == Mode.COMMAND) return;
        if (model == null || !hasMicPermission()) {
            requestRuntimePermissions();
            return;
        }

        try {
            if (wakeRecognizer == null) {
                wakeRecognizer = new Recognizer(model, SAMPLE_RATE, wakeAcceptableWords());
                wakeRecognizer.setWords(true);
                mode = Mode.WAKE;
                resumeWakeListening();
                updateVoiceUi();
            }
        } catch (IOException e) {
            addStatus("Could not start the recognizer: " + e.getMessage(), VIEW_TYPE_PHONE);
            mode = Mode.OFF;
            updateVoiceUi();
        }
    }

    private void stopRecognition() {
        cancelCommandTimeout();
        ui.removeCallbacksAndMessages(null);
        pauseWakeListening();
        if (commandRecognizer != null) commandRecognizer.cancel();
        pendingPartial = "";
        commandBuffer.setLength(0);
        mode = Mode.OFF;
    }

    // Vosk acceptable words: the wake phrases and [unk]
    private static String wakeAcceptableWords() {
        JSONArray words = new JSONArray();
        for (String variant : WAKE_VARIANTS) words.put(variant);
        words.put("[unk]");
        return words.toString();
    }

    // Start Vosk's mic loop to listen for wake phrase
    private void resumeWakeListening() {
        if (speechService != null || wakeRecognizer == null) return;
        try {
            wakeRecognizer.reset();
            speechService = new SpeechService(wakeRecognizer, SAMPLE_RATE);
            speechService.startListening(this);
        } catch (IOException e) {
            addStatus("Could not start the recognizer: " + e.getMessage(), VIEW_TYPE_PHONE);
            mode = Mode.OFF;
            updateVoiceUi();
        }
    }

    // Stop Vosk's mic loop and release the mic, so Google's recognizer can use it
    private void pauseWakeListening() {
        if (speechService == null) return;
        speechService.stop();
        speechService.shutdown();
        speechService = null;
    }

    // Vosk callbacks

    @Override
    public void onPartialResult(String hypothesis) { }

    @Override
    public void onResult(String hypothesis) {
        if (mode != Mode.WAKE) return;
        // Only words at or above MIN_WORD_CONF count so noise in a busy room doesn't wake
        String clean = extractConfidentWords(hypothesis);
        if (clean.isEmpty()) return;
        Log.d(TAG, "wake utterance: " + clean);
        if (wakePhraseTail(clean) != null) beginCommandMode();
    }

    @Override
    public void onFinalResult(String hypothesis) {}

    @Override
    public void onError(Exception exception) {
        addStatus("Recognizer error: " + exception.getMessage(), VIEW_TYPE_PHONE);
        mode = Mode.OFF;
        updateVoiceUi();
    }

    @Override
    public void onTimeout() {}

    // Command (Google / Android) speech recognizer callbacks

    private void startCommandListening() {
        if (mode != Mode.COMMAND) return;
        if (recreateCommandRecognizer && commandRecognizer != null) {
            // Fresh recognizer after an ERROR_CLIENT
            commandRecognizer.destroy();
            commandRecognizer = null;
        }
        recreateCommandRecognizer = false;
        if (commandRecognizer == null) {
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                addStatus("Speech recognition isn't available on this tablet. Install or enable "
                        + "the Google app's speech services.", VIEW_TYPE_PHONE);
                endCommandMode();
                return;
            }
            commandRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
            commandRecognizer.setRecognitionListener(new CommandListener());
        }
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US");
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
        segmentedSession = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !segmentedUnsupported;
        if (segmentedSession) {
            // Keep listening across pauses, the session ends after SILENCE_TIMEOUT_MS of silence
            intent.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION,
                    RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS);
            intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                    SILENCE_TIMEOUT_MS);
        }
        sessionStarted = false;
        commandRecognizer.startListening(intent);
    }

    // Send what was heard (finalized text + any partials pending) and go back to wake mode
    private void finishCommand() {
        String cmd = (commandBuffer + " " + pendingPartial).trim();
        commandBuffer.setLength(0);
        pendingPartial = "";
        endCommandMode();
        if (!cmd.isEmpty()) handleCommand(cmd);
    }

    private void restartCommandListening(long delayMs) {
        cancelCommandRestart();
        commandRestartTask = () -> {
            commandRestartTask = null;
            if (mode == Mode.COMMAND) startCommandListening();
        };
        ui.postDelayed(commandRestartTask, delayMs);
    }

    private void cancelCommandRestart() {
        if (commandRestartTask != null) {
            ui.removeCallbacks(commandRestartTask);
            commandRestartTask = null;
        }
    }

    private final class CommandListener implements android.speech.RecognitionListener {
        @Override public void onReadyForSpeech(Bundle params) {
            clientErrors = 0;
            sessionStarted = true;
        }
        @Override public void onRmsChanged(float rmsdB) {}
        @Override public void onBufferReceived(byte[] buffer) {}
        @Override public void onEvent(int eventType, Bundle params) {}

        @Override
        public void onBeginningOfSpeech() {
            if (mode != Mode.COMMAND || segmentedSession) return;
            userSpeaking = true;
            lastHeardAt = SystemClock.uptimeMillis();
        }

        @Override
        public void onEndOfSpeech() {
            if (mode != Mode.COMMAND || segmentedSession) return;
            userSpeaking = false;
            if (heardSomething()) armCommandTimeout();
        }

        @Override
        public void onPartialResults(Bundle partialResults) {
            if (mode != Mode.COMMAND) return;
            String p = normalize(firstResult(partialResults));
            if (!p.equals(lastPartial) && !isNoise(p)) {
                lastPartial = p;
                pendingPartial = p;
                lastHeardAt = SystemClock.uptimeMillis();
                // Segmented: Google ends the session on silence, timer as a backup
                // Otherwise speech start/end drive the timer
                if (segmentedSession || !userSpeaking) armCommandTimeout();
            }
        }

        @Override
        public void onResults(Bundle results) {
            if (mode != Mode.COMMAND) return;
            userSpeaking = false;
            lastPartial = "";
            pendingPartial = "";
            String text = firstResult(results);
            Log.d(TAG, "command utterance: " + text);
            if (!text.isEmpty()) findEnd(text);
            if (mode != Mode.COMMAND) return;

            if (segmentedSession) { finishCommand(); }
            else { restartCommandListening(RESTART_AFTER_RESULT_MS); }
        }

        @Override
        public void onSegmentResults(@NonNull Bundle segmentResults) {
            if (mode != Mode.COMMAND) return;
            lastPartial = "";
            pendingPartial = "";
            String text = firstResult(segmentResults);
            Log.d(TAG, "command segment: " + text);
            if (text.isEmpty()) return;
            lastHeardAt = SystemClock.uptimeMillis();
            findEnd(text);   // ends the command on "I'm finished" if noisy environment
        }

        // Segmented session ended after SILENCE_TIMEOUT_MS
        @Override
        public void onEndOfSegmentedSession() {
            if (mode != Mode.COMMAND) return;
            finishCommand();
        }

        @Override
        public void onError(int error) {
            if (mode != Mode.COMMAND) return;
            userSpeaking = false;
            if (segmentedSession && !sessionStarted && error != SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                // The recognizer wouldn't start a segmented session, use the restart loop from now on
                segmentedUnsupported = true;
                recreateCommandRecognizer = true;
                restartCommandListening(300);
                return;
            }
            if (segmentedSession && heardSomething()
                    && (error == SpeechRecognizer.ERROR_NO_MATCH
                        || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                finishCommand();   // the session ended on silence after the user spoke
                return;
            }
            switch (error) {
                case SpeechRecognizer.ERROR_NO_MATCH:
                case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                    // Nothing heard, keep listening until the silence timer ends it
                    restartCommandListening(100);
                    break;
                case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                    restartCommandListening(300);
                    break;
                case SpeechRecognizer.ERROR_CLIENT:
                    // A start that overlapped the previous session, start over with a fresh recognizer
                    if (++clientErrors < MAX_CLIENT_ERRORS) {
                        Log.w(TAG, "speech recognizer ERROR_CLIENT, restarting (" + clientErrors + ")");
                        recreateCommandRecognizer = true;
                        restartCommandListening(300);
                        break;
                    }
                    addStatus("Speech recognition error: " + describeSpeechError(error), VIEW_TYPE_PHONE);
                    endCommandMode();
                    break;
                default:
                    addStatus("Speech recognition error: " + describeSpeechError(error), VIEW_TYPE_PHONE);
                    endCommandMode();
            }
        }
    }

    @NonNull
    private static String firstResult(@Nullable Bundle b) {
        if (b == null) return "";
        ArrayList<String> list = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        return list == null || list.isEmpty() || list.get(0) == null ? "" : list.get(0).trim();
    }

    private static String describeSpeechError(int error) {
        return switch (error) {
            case SpeechRecognizer.ERROR_AUDIO -> "microphone problem";
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "no microphone permission";
            case SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                    "no internet connection";
            case SpeechRecognizer.ERROR_SERVER -> "speech server error";
            case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                 SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "English isn't available";
            case SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "too many requests";
            case SpeechRecognizer.ERROR_CLIENT -> "the recognizer kept failing to start (code 5)";
            default -> "code " + error;
        };
    }

    private void findEnd(@NonNull String text){
        String t = normalize(text);
        String stopPhrase = null;
        for (String phrase : STOP_PHRASES) {
            if (t.equals(phrase) || t.endsWith(" " + phrase)) {
                stopPhrase = phrase;
                break;
            }
        }
        boolean stop = stopPhrase != null;
        String body = stop ? t.substring(0, t.length() - stopPhrase.length()).trim() : t;

        if(!isNoise(body)){
            if (commandBuffer.length() > 0) commandBuffer.append(' ');
            commandBuffer.append(body);
            if (!stop) armCommandTimeout();
        }

        if(stop) {
            String cmd = commandBuffer.toString().trim();
            commandBuffer.setLength(0);
            endCommandMode();

            if(!cmd.isEmpty()) handleCommand(cmd);
        }
    }

    // Wake phrase heard, or the button pressed -> hand the mic to Google for the command
    private void beginCommandMode() {
        if (mode != Mode.WAKE) return;
        stopSpeaking();   // the user is interrupting
        pauseWakeListening();
        mode = Mode.COMMAND;
        userSpeaking = false;
        clientErrors = 0;
        segmentedSession = false;
        lastPartial = "";
        pendingPartial = "";
        commandBuffer.setLength(0);
        updateVoiceUi();
        armCommandTimeout();
        startCommandListening();
    }

    private void endCommandMode() {
        cancelCommandTimeout();
        cancelCommandRestart();
        if (mode != Mode.COMMAND) return;
        if (commandRecognizer != null) commandRecognizer.cancel();
        mode = Mode.WAKE;
        userSpeaking = false;
        lastPartial = "";
        pendingPartial = "";
        commandBuffer.setLength(0);
        resumeWakeListening();
        updateVoiceUi();
        flushHeldSpeech();   // replies that came in while the user was talking
    }

    private void speakRobot(@NonNull String text) {
        if (!ttsReady || mode == Mode.COMMAND) {
            heldSpeech.add(text);
            return;
        }
        // long replies go in pieces
        int max = Math.max(1, TextToSpeech.getMaxSpeechInputLength() - 1);
        String rest = text;
        while (!rest.isEmpty()) {
            int end = rest.length();
            if (end > max) {
                end = rest.lastIndexOf(' ', max);
                if (end <= 0) end = max;
            }
            tts.speak(rest.substring(0, end), TextToSpeech.QUEUE_ADD, null, "robot-" + (utteranceSeq++));
            rest = rest.substring(end).trim();
        }
    }

    private void flushHeldSpeech() {
        if (!ttsReady || mode == Mode.COMMAND || heldSpeech.isEmpty()) return;
        List<String> pending = new ArrayList<>(heldSpeech);
        heldSpeech.clear();
        for (String text : pending) speakRobot(text);
    }

    private void stopSpeaking() {
        if (tts != null) tts.stop();   // drops anything queued too
        heldSpeech.clear();
    }

    private void armCommandTimeout() {

        cancelCommandTimeout();

        long delay;
        if (!heardSomething()) {
            delay = COMMAND_TIMEOUT_MS;
        } else if (segmentedSession) {
            delay = MAX_SPEAKING_MS;
        } else {
            delay = SILENCE_TIMEOUT_MS;
        }
        postCommandTimeout(delay);
    }

    private boolean heardSomething() {
        return commandBuffer.length() > 0 || !pendingPartial.isEmpty();
    }

    private void postCommandTimeout(long delay) {
        commandTimeoutTask = () -> {
            commandTimeoutTask = null;
            if (userSpeaking) {
                // Still talking, wait for end of speech
                long quietFor = SystemClock.uptimeMillis() - lastHeardAt;
                if (quietFor < MAX_SPEAKING_MS) {
                    postCommandTimeout(MAX_SPEAKING_MS - quietFor);
                    return;
                }
            }
            finishCommand();   // includes words Google heard but hadn't finalized yet
        };

        ui.postDelayed(commandTimeoutTask, delay);
    }

    private void cancelCommandTimeout() {
        if (commandTimeoutTask != null) {
            ui.removeCallbacks(commandTimeoutTask);
            commandTimeoutTask = null;
        }
    }

    @Nullable
    private String wakePhraseTail(@NonNull String text) {
        String s = normalize(text);
        for (String variant : WAKE_VARIANTS) {
            int idx = s.indexOf(variant);
            if (idx >= 0) {
                return s.substring(idx + variant.length()).trim();
            }
        }
        return null;
    }

    private static String normalize(@NonNull String s) {
        return s.toLowerCase(Locale.US)
                .replaceAll("[^a-z0-9 ]", "")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private String extractConfidentWords(String json){
        if (json == null) return "";
        try{
            JSONObject o = new JSONObject(json);
            JSONArray words = o.optJSONArray("result");
            if (words == null) return normalize(o.optString("text", ""));

            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < words.length(); i++) {
                JSONObject w = words.getJSONObject(i);
                if(w.optDouble("conf", 1.0) >= MIN_WORD_CONF) {
                    sb.append(w.optString("word", "")).append(' ');
                }
            }
            return normalize(sb.toString());
        } catch (JSONException e){
            return "";
        }
    }

    private boolean isNoise(String text){
        if (text.isEmpty()) return true;
        for (String w : text.split(" ")){
            if (!FILLER.contains(w)) return false;
        }

        return true;
    }

    // "Shutdown" button / phrase -> end the robot stack on the kit.
    private void stopRobot() {
        if (!KitMessages.stopRobot()) {
            addStatus("Not connected to the kit.", VIEW_TYPE_PHONE);
        }
    }

    private void handleCommand(@NonNull String raw) {
        String text = normalize(raw);
        if (text.isEmpty()) return;

        if (DONE_PHRASES.contains(text)) {
            addStatus(text, VIEW_TYPE_YOU);
            stopRobot();
            return;
        }

        addStatus(text, VIEW_TYPE_YOU);

        if (text.contains("never mind") || text.contains("cancel")) {
            return;
        }
        if (text.contains("connect")) {
            connectToKit();
            return;
        }
        if (!KitMessages.sendInstruction(text)) {
            addStatus("Not connected to the kit — say \u201Chey robot, connect\u201D first.", VIEW_TYPE_PHONE);
        }
    }

    private void updateVoiceUi() {
        runOnUiThread(() -> {
            if(speakMode){
                switch (mode) {
                    case COMMAND:
                        startStopButton.setText("Listening\u2026");
                        startStopButton.setBackgroundTintList(
                                ColorStateList.valueOf(Color.parseColor("#2E7D32")));
                        startStopButton.setEnabled(true);
                        break;
                    case WAKE:
                        startStopButton.setText("Say \u201CHey Robot\u201D");
                        startStopButton.setBackgroundTintList(
                                ColorStateList.valueOf(Color.parseColor("#37474F")));
                        startStopButton.setEnabled(true);
                        break;
                    case LOADING:
                        startStopButton.setText("Loading\u2026");
                        startStopButton.setBackgroundTintList(
                                ColorStateList.valueOf(Color.parseColor("#9E9E9E")));
                        startStopButton.setEnabled(false);
                        break;
                    default:
                        startStopButton.setText("Voice off");
                        startStopButton.setBackgroundTintList(
                                ColorStateList.valueOf(Color.parseColor("#9E9E9E")));
                        startStopButton.setEnabled(false);
                }
            }
            else{
                startStopButton.setText("Start");
                startStopButton.setBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(this, R.color.mh_1)));
            }

            doneButton.setText(speakMode ? "“Hey Robot, Shutdown”" : "Shutdown");

        });
    }

    // Show a result for each config reply
    @Override
    public void onConfigReply(@NonNull JSONObject reply) {
        String message = reply.optString("message", "");
        if (!reply.optBoolean("ok", false)) {
            addStatus("Config update failed: " + (message.isEmpty() ? "unknown error" : message),
                    VIEW_TYPE_PHONE);
        } else if (!message.isEmpty()) {
            addStatus("Config: " + message, VIEW_TYPE_PHONE);
        }
    }

    // transport & addr for address current comm settings
    @Nullable
    private String settingsTarget() {
        if (settings.isBle()) return "ble:";   // BLE needs no address
        String address = settings.isBluetooth() ? settings.getKitMac() : settings.getKitHost();
        if (address == null || address.trim().isEmpty()) return null;
        return (settings.isBluetooth() ? "bluetooth:" : "wifi:") + address.trim();
    }

    // tell the user which address is missing
    private void reportMissingAddress() {
        addStatus(settings.isBluetooth()
                        ? "No kit selected. Open Settings and pick the kit's Bluetooth device."
                        : "No kit address set. Open Settings and enter the kit's IP.",
                VIEW_TYPE_PHONE);
        setConnectedUi(false);
    }

    private void onSettingsClosed() {
        String target = settingsTarget();
        if (target == null) {
            reportMissingAddress();
            return;
        }
        // reconnect if the transport or its address changed, or we aren't connected
        if (!target.equals(connectedTarget) || !KitMessages.isConnected()) {
            if(DEBUGGING) addStatus("Settings changed. Reconnecting to " + target + "\u2026", VIEW_TYPE_PHONE);
            connectToKit();
        }
    }

    private void connectToKit() {
        String host = settings.getKitHost();
        String type = settings.isBluetooth() ? "Bluetooth"
                : (settings.isBle() ? "BLE" : "WiFi");

        String target = settingsTarget();
        if (target == null) {
            reportMissingAddress();
            return;
        }

        if (kit != null) {
            KitMessages.setLink(null);
            kit.disconnect();
        }

        connectedTarget = target;
        kit = settings.isBluetooth()
                ? new BluetoothKitLink(settings.getKitMac(), this)
                : (settings.isBle() ? new BleKitLink(this) : new TcpClientKitLink(host, KIT_PORT, this));
        KitMessages.setLink(kit);
        KitMessages.setWifi(settings.getWifiSsid(), settings.getWifiPassword());
        addStatus("Connecting over " + type + "\u2026", VIEW_TYPE_PHONE);
        startConnectCountdown();
        kit.connect();
    }

    private void startConnectCountdown() {
        runOnUiThread(() -> {
            cancelConnectCountdown();
            connectButton.setVisibility(VISIBLE);
            connectButton.setEnabled(false);

            connectTimer = new CountDownTimer(CONNECT_TIMEOUT, 1000) {
                @Override public void onTick(long l) {
                    connectButton.setText("Connecting\u2026 " + ((l + 999) / 1000) + "s");
                }
                @Override public void onFinish() {
                    connectTimer = null;
                    addStatus("Could not connect within 30 seconds. Tap Connect to try again.", VIEW_TYPE_PHONE);
                    connectButton.setText("Connect");
                    connectButton.setEnabled(true);
                    KitMessages.disconnectQuietly();
                }
            }.start();
        });
    }

    private void cancelConnectCountdown() {
        if (connectTimer != null) {
            connectTimer.cancel();
            connectTimer = null;
        }
    }

    private void setConnectedUi(boolean connected) {
        runOnUiThread(() -> {
            if (connected) {
                addStatus("Connected to kit!", VIEW_TYPE_PHONE);
                cancelConnectCountdown();
                connectButton.setVisibility(GONE);
                doneButton.setVisibility(VISIBLE);
            } else {
                doneButton.setVisibility(GONE);
                connectButton.setText("Connect");
                connectButton.setVisibility(VISIBLE);
                connectButton.setEnabled(true);
            }
        });
    }

    // status from the kit
    @Override public void onKitStatus(@NonNull String text) {
        addStatus(text, VIEW_TYPE_ROBOT);
        if (!text.startsWith(ERROR_PREFIX)) speakRobot(text);
    }

    @Override public void onKitConnectionChanged(boolean connected, @NonNull String detail) {
        setConnectedUi(connected);
        if (!detail.isEmpty()) toast(detail);
    }

    @Override public void onDbgMsg(@NonNull String msg) {
        if(DEBUGGING) runOnUiThread(() -> addStatus("Dbg: " + msg, VIEW_TYPE_PHONE));
    }

    @Override
    public void onKitCamera(@NonNull String streamUrl) {
        runOnUiThread(() -> {
            // Mimic the original layout using an HTML payload
            String htmlData = "<html><head><style>"
                    + "body { margin: 0; background-color: #1a1a1a; display: flex; justify-content: center; align-items: center; height: 100vh; }"
                    + "img { width: 100%; height: 100%; object-fit: contain; }"
                    + "</style></head><body>"
                    + "<img src=\"" + streamUrl + "\" alt=\"Camera Feed Link\">"
                    + "</body></html>";

            // Load the loopback network content string into the UI container window
            frameView.loadDataWithBaseURL(null, htmlData, "text/html", "UTF-8", null);
        });
    }

    private void addStatus(@NonNull String text, int fromYou) {
        runOnUiThread(() -> {
            ChatMessage newMessage = new ChatMessage(text, fromYou);
            messageList.add(newMessage);
            chatAdapter.notifyItemInserted(messageList.size() - 1);
            recyclerView.scrollToPosition(messageList.size() - 1);
        });
    }

    private void toast(@NonNull String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private boolean hasMicPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestRuntimePermissions() {
        ArrayList<String> needed = new ArrayList<>();
        if (!hasMicPermission()) needed.add(Manifest.permission.RECORD_AUDIO);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            String[] bt = {
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_ADVERTISE
            };
            for (String p : bt) {
                if (ContextCompat.checkSelfPermission(this, p)
                        != PackageManager.PERMISSION_GRANTED) {
                    needed.add(p);
                }
            }
        }

        //permissions all already granted, still load the vosk model
        if (needed.isEmpty()) {
            if(speakMode) loadModel();
        } else {
            permissionLauncher.launch(needed.toArray(new String[0]));
        }
    }
}
