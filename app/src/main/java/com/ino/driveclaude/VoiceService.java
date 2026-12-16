package com.ino.driveclaude;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * 「聞く → Claudeに聞く → 読み上げる → また聞く」のループを回す前面サービス。
 * 前面サービスにしているので、ナビなど他のアプリを表示中も会話を続けられる。
 */
public class VoiceService extends Service implements RecognitionListener, TextToSpeech.OnInitListener {

    interface Ui {
        void onState(String state, String status);
        void onLog(String kind, String text);
    }

    static final String ACTION_STOP = "com.ino.driveclaude.STOP";
    static final String ACTION_RESET = "com.ino.driveclaude.RESET";
    private static final String CHANNEL = "voice";
    private static final int NOTIF_ID = 1;
    private static final int MAX_HISTORY = 20;

    private static final Pattern STOP_WORDS = Pattern.compile("^(ストップ|停止|終わり|おわり|終了|おしまい)[。!！]?$");
    private static final Pattern RESET_WORDS = Pattern.compile("^(リセット|会話をリセット|最初から)[。!！]?$");

    static volatile VoiceService instance;
    static volatile Ui ui;
    static final List<String[]> logBuf = new ArrayList<>();
    static volatile String curState = "stopped";
    static volatile String curStatus = "タップで開始";

    private final Handler h = new Handler(Looper.getMainLooper());
    private final ExecutorService ex = Executors.newSingleThreadExecutor();
    private Prefs prefs;
    private SpeechRecognizer sr;
    private TextToSpeech tts;
    private boolean ttsReady;
    private ToneGenerator tone;
    private JSONArray history = new JSONArray();
    private boolean running;
    private boolean stopAfterSpeech;
    private int silent;
    private int uttSeq;
    private final List<String[]> transcript = java.util.Collections.synchronizedList(new ArrayList<>());
    private long sessionStartMs;
    private RunCoach coach;
    private HeartRate heart;
    private final List<String> pendingSay = new ArrayList<>();
    static final String EXTRA_RUN = "run";
    private static final Pattern RUN_START = Pattern.compile(".*(ランニング(モード)?(を)?(開始|スタート|始め)|ジョギング(を)?(開始|始め)).*|^(じゃあ|では)?(今から|これから|そろそろ|ちょっと)?(走ります|走る|走ってくる|走ってきます)(ね|よ)?[。!！]?$");
    private static final Pattern RUN_STOP = Pattern.compile(".*(ランニング(モード)?(を)?(終了|終わり|やめ|止め)|走り終わ|走るのやめ).*");
    private static final Pattern RUN_STATUS = Pattern.compile(".*(ペース|何キロ|距離|心拍|タイム).*");

    // ---------- lifecycle ----------

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        prefs = new Prefs(this);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "音声会話", NotificationManager.IMPORTANCE_LOW));
        int fgType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            fgType |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION; // ランニングモードでGPSを使うため
        }
        startForeground(NOTIF_ID, buildNotification(), fgType);
        try {
            tone = new ToneGenerator(AudioManager.STREAM_MUSIC, 60);
        } catch (RuntimeException e) {
            tone = null;
        }
        running = true;
        setState("thinking", "準備中…");
        createRecognizer();
        tts = new TextToSpeech(this, this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopAll();
        } else if (intent != null && ACTION_RESET.equals(intent.getAction())) {
            resetHistory();
        } else if (intent != null && intent.getBooleanExtra(EXTRA_RUN, false) && coach == null) {
            h.postDelayed(this::startRun, 1500); // 音声の準備ができてから始める
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        running = false;
        endRunQuiet();
        h.removeCallbacksAndMessages(null);
        if (sr != null) { try { sr.destroy(); } catch (Exception ignored) { } sr = null; }
        if (tts != null) { try { tts.stop(); tts.shutdown(); } catch (Exception ignored) { } tts = null; }
        if (tone != null) { tone.release(); tone = null; }
        ex.shutdownNow();
        instance = null;
        setState("stopped", "タップで開始");
        super.onDestroy();
    }

    private Notification buildNotification() {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, VoiceService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Talk to AI")
                .setContentText("音声会話中（「ストップ」で終了）")
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_stat), "停止", stop).build())
                .build();
    }

    // ---------- public controls ----------

    void resetHistory() {
        history = new JSONArray();
        log("sys", "会話をリセットしました");
    }

    void stopAll() {
        if (running) summarizeAsync();
        running = false;
        endRunQuiet();
        h.removeCallbacksAndMessages(null);
        if (sr != null) { try { sr.cancel(); } catch (Exception ignored) { } }
        if (tts != null) { try { tts.stop(); } catch (Exception ignored) { } }
        setState("stopped", "タップで開始");
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    // ---------- ランニングモード ----------

    private void startRun() {
        if (coach != null || !running) return;
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            speak("位置情報の許可がありません。アプリのランニングボタンから始めてください。");
            return;
        }
        coach = new RunCoach(this, prefs, this::announce);
        if (!coach.start()) {
            coach = null;
            speak("GPSを使えませんでした。位置情報がオンか確認してください。");
            return;
        }
        log("sys", "ランニングモード開始（" + prefs.runKm() + "kmごとに知らせます）");
        if (checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) == android.content.pm.PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            heart = new HeartRate(this, new HeartRate.Listener() {
                @Override public void onBpm(int bpm) { if (coach != null) coach.onHeartRate(bpm); }
                @Override public void onState(String msg) { log("sys", msg); }
            });
            heart.start();
        }
        speak("ランニングモードを始めます。" + prefs.runKm() + "キロごとにペースをお知らせします。話しかければ何でも答えます。");
    }

    private void stopRun() {
        if (coach == null) { speak("ランニングモードは動いていません。"); return; }
        String s = coach.stop();
        coach = null;
        if (heart != null) { heart.stop(); heart = null; }
        log("sys", s);
        speak(s);
    }

    private void endRunQuiet() {
        if (coach != null) { coach.stop(); coach = null; }
        if (heart != null) { heart.stop(); heart = null; }
    }

    /** ペースの案内などを話す。いま考え中・話し中なら終わるまで待つ。 */
    private void announce(String text) {
        log("ai", text);
        if ("listening".equals(curState) && running) {
            if (sr != null) { try { sr.cancel(); } catch (Exception ignored) { } }
            speak(text);
        } else {
            pendingSay.add(text);
        }
    }

    // ---------- UI bridge ----------

    private void setState(String state, String status) {
        curState = state;
        curStatus = status;
        Ui u = ui;
        if (u != null) h.post(() -> u.onState(state, status));
    }

    private void log(String kind, String text) {
        synchronized (logBuf) {
            logBuf.add(new String[]{kind, text});
            while (logBuf.size() > 100) logBuf.remove(0);
        }
        Ui u = ui;
        if (u != null) h.post(() -> u.onLog(kind, text));
    }

    private void beep(int type, int ms) {
        if (tone != null) {
            try { tone.startTone(type, ms); } catch (Exception ignored) { }
        }
    }

    // ---------- TTS ----------

    @Override
    public void onInit(int status) {
        ttsReady = status == TextToSpeech.SUCCESS;
        if (ttsReady) {
            tts.setLanguage(Locale.JAPAN);
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) { }
                @Override public void onDone(String id) { h.post(VoiceService.this::afterSpeech); }
                @Override public void onError(String id) { h.post(VoiceService.this::afterSpeech); }
            });
        } else {
            log("sys", "読み上げ機能を初期化できませんでした。返事は画面に表示します。");
        }
        if (prefs.activeKey().isEmpty()) {
            log("sys", "APIキーが未設定です。設定から入力してください。");
            stopAll();
            return;
        }
        listen();
    }

    private void speak(String text) {
        String t = Claude.forSpeech(text);
        if (!ttsReady || tts == null || t.isEmpty()) {
            h.postDelayed(this::afterSpeech, 300);
            return;
        }
        setState("speaking", "");
        tts.setSpeechRate(prefs.rate());
        tts.speak(t, TextToSpeech.QUEUE_FLUSH, null, "u" + (++uttSeq));
    }

    private void afterSpeech() {
        if (stopAfterSpeech) { stopAll(); return; }
        if (running && !pendingSay.isEmpty()) { speak(pendingSay.remove(0)); return; }
        if (running) listen();
    }

    // ---------- speech recognition ----------

    private void createRecognizer() {
        if (sr != null) { try { sr.destroy(); } catch (Exception ignored) { } }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            log("sys", "この端末では音声認識が使えません。Googleアプリが入っているか確認してください。");
            sr = null;
            return;
        }
        sr = SpeechRecognizer.createSpeechRecognizer(this);
        sr.setRecognitionListener(this);
    }

    private void listen() {
        if (!running) return;
        if (sr == null) createRecognizer();
        if (sr == null) { stopAll(); return; }
        setState("listening", "話しかけてください");
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP");
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
        try {
            sr.startListening(i);
        } catch (Exception e) {
            createRecognizer();
            h.postDelayed(this::listen, 800);
        }
    }

    @Override public void onReadyForSpeech(Bundle params) { }
    @Override public void onBeginningOfSpeech() { }
    @Override public void onRmsChanged(float rmsdB) { }
    @Override public void onBufferReceived(byte[] buffer) { }
    @Override public void onEndOfSpeech() { }
    @Override public void onEvent(int eventType, Bundle params) { }

    @Override
    public void onPartialResults(Bundle b) {
        ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (r != null && !r.isEmpty() && !r.get(0).isEmpty()) setState("listening", r.get(0));
    }

    @Override
    public void onResults(Bundle b) {
        if (!running) return;
        ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        String text = (r == null || r.isEmpty()) ? "" : r.get(0).trim();
        if (text.isEmpty()) { onSilence(); return; }
        handleUtterance(text);
    }

    @Override
    public void onError(int error) {
        if (!running) return;
        switch (error) {
            case SpeechRecognizer.ERROR_NO_MATCH:
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                onSilence();
                break;
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                log("sys", "マイクの使用が許可されていません。アプリの権限で許可してください。");
                stopAll();
                break;
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
            case SpeechRecognizer.ERROR_SERVER:
                setState("listening", "電波待ち…");
                h.postDelayed(this::listen, 2000);
                break;
            default:
                // ERROR_RECOGNIZER_BUSY / ERROR_CLIENT など: 作り直して再開
                createRecognizer();
                h.postDelayed(this::listen, 800);
                break;
        }
    }

    private void onSilence() {
        silent++;
        h.postDelayed(this::listen, silent > 3 ? 1200 : 200);
    }

    // ---------- conversation ----------

    private void handleUtterance(String text) {
        silent = 0;
        log("me", text);
        if (transcript.isEmpty()) sessionStartMs = System.currentTimeMillis();
        transcript.add(new String[]{"ユーザー", text});

        if (RUN_STOP.matcher(text).matches()) { stopRun(); return; }
        if (coach == null && RUN_START.matcher(text).matches()) { startRun(); return; }
        if (coach != null && text.length() <= 14 && RUN_STATUS.matcher(text).matches()) {
            String st = coach.statusSpeech();
            log("ai", st);
            speak(st);
            return;
        }
        if (STOP_WORDS.matcher(text).matches()) {
            stopAfterSpeech = true;
            speak("終了します。");
            return;
        }
        if (RESET_WORDS.matcher(text).matches()) {
            resetHistory();
            speak("リセットしました。");
            return;
        }

        try {
            history.put(new JSONObject().put("role", "user").put("content", text));
            while (history.length() > MAX_HISTORY) history.remove(0);
            while (history.length() > 0 && !"user".equals(history.getJSONObject(0).optString("role"))) history.remove(0);
        } catch (Exception ignored) { }

        setState("thinking", "考え中…");
        beep(ToneGenerator.TONE_PROP_BEEP, 80);
        final JSONArray snapshot;
        try {
            snapshot = new JSONArray(history.toString());
        } catch (Exception e) {
            return;
        }
        ex.submit(() -> {
            try {
                String reply = Claude.ask(getApplicationContext(), prefs, snapshot);
                if (reply.isEmpty()) reply = "すみません、うまく答えられませんでした。";
                final String fr = reply;
                h.post(() -> {
                    if (!running) return;
                    try { history.put(new JSONObject().put("role", "assistant").put("content", fr)); } catch (Exception ignored) { }
                    log("ai", fr);
                    transcript.add(new String[]{"Claude", fr});
                    speak(fr);
                });
            } catch (Claude.ApiException e) {
                h.post(() -> {
                    dropLastUser();
                    log("sys", "APIエラー(" + e.code + "): " + e.getMessage());
                    String em = e.getMessage() == null ? "" : e.getMessage().toLowerCase(java.util.Locale.ROOT);
                    boolean creditOut = e.code == 402 || ((e.code == 400 || e.code == 429)
                            && (em.contains("credit") || em.contains("balance") || em.contains("billing") || em.contains("insufficient")));
                    if (e.code == Budget.ERR_STOPPED) {
                        stopAfterSpeech = true;
                        speak(e.getMessage());
                    } else if (e.code == 401 || e.code == 403) {
                        stopAfterSpeech = true;
                        speak("APIキーが正しくないようです。設定を確認してください。");
                    } else if (creditOut) {
                        stopAfterSpeech = true;
                        speak("AI会社側のクレジットが切れたようです。止めました。設定で別のAIに切り替えるか、クレジットを追加してください。");
                    } else if (e.code == 429) {
                        speak("利用上限に達しました。少し待ってからもう一度どうぞ。");
                    } else if (e.code == 500 || e.code == 503 || e.code == 504) {
                        speak("AIが混み合っています。少し待ってから、もう一度話しかけてください。");
                    } else {
                        speak("エラーが起きました。もう一度どうぞ。");
                    }
                });
            } catch (Exception e) {
                h.post(() -> {
                    dropLastUser();
                    log("sys", "通信エラー: " + e.getClass().getSimpleName() + " " + e.getMessage());
                    speak("通信できませんでした。もう一度どうぞ。");
                });
            }
        });
    }

    /** 会話が2往復以上あれば、終了時にまとめを作って保存する（記憶も更新）。 */
    private void summarizeAsync() {
        final List<String[]> copy;
        final long startMs;
        synchronized (transcript) {
            int turns = 0;
            for (String[] t : transcript) if ("ユーザー".equals(t[0])) turns++;
            if (turns < 2 || prefs.activeKey().isEmpty()) return;
            copy = new ArrayList<>(transcript);
            transcript.clear();
            startMs = sessionStartMs > 0 ? sessionStartMs : System.currentTimeMillis();
            sessionStartMs = 0;
        }
        final android.content.Context app = getApplicationContext();
        log("sys", "会話のまとめを作成中…");
        new Thread(() -> log("sys", saveSummary(app, copy, startMs))).start();
    }

    /** まとめを作り、記録と記憶に保存して結果メッセージを返す。 */
    private static String saveSummary(android.content.Context app, List<String[]> copy, long startMs) {
        Prefs pr = new Prefs(app);
        StringBuilder sb = new StringBuilder();
        JSONArray tr = new JSONArray();
        for (String[] t : copy) {
            sb.append(t[0]).append(": ").append(t[1]).append('\n');
            try { tr.put(new JSONObject().put("who", t[0]).put("text", t[1])); } catch (Exception ignored) { }
        }
        try {
            JSONObject r = Claude.summarize(app, pr, sb.toString());
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.JAPAN);
            JSONObject session = new JSONObject()
                    .put("time", f.format(new java.util.Date(startMs)))
                    .put("title", r.optString("title", "会話"))
                    .put("summary", r.optString("summary"))
                    .put("decisions", r.optJSONArray("decisions") == null ? new JSONArray() : r.optJSONArray("decisions"))
                    .put("todos", r.optJSONArray("todos") == null ? new JSONArray() : r.optJSONArray("todos"))
                    .put("transcript", tr);
            Store.addSession(app, session);
            JSONArray facts = r.optJSONArray("facts");
            if (facts != null) for (int i = 0; i < facts.length(); i++) {
                String fct = facts.optString(i).trim();
                if (!fct.isEmpty()) Store.addMemory(app, fct);
            }
            return "会話のまとめを保存しました（📝記録 で見られます）";
        } catch (Exception e) {
            return "まとめの作成に失敗しました: " + e.getMessage();
        }
    }

    private void dropLastUser() {
        try {
            int last = history.length() - 1;
            if (last >= 0 && "user".equals(history.getJSONObject(last).optString("role"))) history.remove(last);
        } catch (Exception ignored) { }
    }
}
