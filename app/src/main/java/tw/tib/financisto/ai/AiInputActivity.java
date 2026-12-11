package tw.tib.financisto.ai;

import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import tw.tib.financisto.R;
import tw.tib.financisto.activity.AbstractTransactionActivity;
import tw.tib.financisto.activity.MainActivity;
import tw.tib.financisto.activity.TransactionActivity;
import tw.tib.financisto.activity.TransferActivity;
import tw.tib.financisto.db.DatabaseAdapter;
import tw.tib.financisto.model.Account;
import tw.tib.financisto.model.Category;
import tw.tib.financisto.model.Transaction;

import java.util.List;

/**
 * AI 一句話記帳輸入頁（功能 1）。
 *
 * 語音有兩種：
 * - **內建**：手機的系統預設語音辨識服務（{@link SystemSpeech}），講話中文字即時串流進輸入框。
 *   什麼時候算講完由該服務決定（服務是可換的，停頓多久切掉可以在服務那邊調）；
 *   點麥克風＝提早收尾，取消＝丟掉這一輪、輸入框回到開講前。
 *   帳戶名稱當偏好詞彙帶給服務（{@link SystemSpeech#accountVocab}），服務支援就會偏向這些詞。
 * - **雲端**：app 自己錄音，講完把 WAV 送雲端轉寫或直解（就地錄音，見下方雲端段）。
 *
 * 每按一次麥克風＝一段辨識，文字**接在輸入框現有內容後面**（游標移到最後），
 * 所以接著講會自然累加、永不覆蓋；一輪被服務中途切斷時，已經出現的字照樣留下。
 * 是否辨識完直接送解析由 AI 設定的「辨識完之後」決定（記在 prefs，預設直接送）。
 *
 * 送解析後：一句話 → OpenAI 解析（背景執行緒）→ 寫一筆 draft template → 用 duplicate
 * prefill 拉起原生 {@link TransactionActivity}（繼承全部驗證/存檔）→ 回來刪 draft。
 */
public class AiInputActivity extends ComponentActivity {

    /** 由 Blotter 傳入的預設帳戶（帳戶 blotter 時），模型解析不出帳戶時當退路。 */
    public static final String ACCOUNT_ID_EXTRA = "accountId";
    /** true = 一進畫面就直接開語音辨識（點麥克風圖示的入口用）。 */
    public static final String START_VOICE_EXTRA = "startVoice";
    /**
     * 帶一段現成文字進來（目前只有「通知直接記一筆」用）：填進輸入框並直接送解析，
     * 走的是與語音完全相同的後半段（解析 → draft → 預填原生交易頁 → 使用者確認）。
     */
    public static final String TEXT_EXTRA = "text";
    /** 搭配 {@link #TEXT_EXTRA}：這段文字的來源標籤，寫進 AiLog 的 stt 欄。 */
    public static final String TEXT_SOURCE_EXTRA = "textSource";
    /**
     * 搭配 {@link #TEXT_EXTRA}：這段文字「發生」的時間，模型沒解析出日期時當交易時間。
     *
     * 通知列表帶通知的 postTime 進來——日誌留 7 天，事後拿三天前那則通知記帳，交易時間
     * 該是通知發出的時間而不是按下去的當下。語音入口不帶（講的當下就是現在）。
     */
    public static final String BASE_TIME_EXTRA = "baseTime";
    /**
     * 桌面捷徑用的 action（見 xml/shortcuts.xml 與設定頁的「加語音捷徑到桌面」）。
     * 走 action 而非 extra：shortcuts.xml 的 &lt;intent&gt; 不支援自訂 extra，
     * 而 app 內部啟動一律用不帶 action 的 explicit intent，兩者天然分得開。
     */
    public static final String ACTION_VOICE_INPUT = "tw.tib.financisto.ai.action.VOICE_INPUT";

    private static final int REQ_CONFIRM = 3001;
    private static final int REQ_MIC_PERMISSION = 3003;

    private DatabaseAdapter db;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    private EditText inputText;
    private ImageButton parseButton;
    private ProgressBar progress;
    private TextView statusText;

    // --- 雲端模式就地錄音狀態（內建模式用不到這些） ---
    private ImageButton voiceButton;
    private TextView voiceLabel;
    private Button voiceCancelButton;
    private Button voiceRetryButton;
    private WavAudioRecorder recorder;
    private java.io.File recWav;
    private java.io.File retryWav;      // 辨識/解析失敗保留的錄音，「重試」重送
    private boolean recording = false;
    private boolean voiceWorking = false;
    private long recStartedAt;
    private final android.os.Handler recHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    /** 麥克風動畫的縮放基準（閒置與動畫起點都用它，開錄不會突然縮一下）與峰值擺幅。 */
    private static final float MIC_BASE_SCALE = 0.7f;
    private static final float MIC_PULSE_RANGE = 0.55f;
    /** 錄音動畫的平滑後縮放值（低通，免得跟著峰值抖）。 */
    private float recPulse = MIC_BASE_SCALE;

    // --- 內建模式：系統語音辨識服務的一輪（null＝沒在聽） ---
    private SystemSpeech speech;
    /** 開講前輸入框的內容；串流文字接在它後面，取消時還原成它。 */
    private String speechBase = "";
    private float speechRms;
    private final Runnable recTicker = new Runnable() {
        @Override public void run() {
            if (!recording && speech == null) return;
            long sec = (System.currentTimeMillis() - recStartedAt) / 1000;
            voiceLabel.setText(getString(R.string.ai_voice_recording_label,
                    String.format(java.util.Locale.US, "%d:%02d", sec / 60, sec % 60)));
            float level = recorder != null ? recorder.getAmplitude() / 32767f
                    : speech != null ? Math.max(0f, Math.min(1f, speechRms / 10f)) : 0f;
            float target = MIC_BASE_SCALE + level * MIC_PULSE_RANGE;
            recPulse += (target - recPulse) * 0.5f;
            voiceButton.setScaleX(recPulse);
            voiceButton.setScaleY(recPulse);
            recHandler.postDelayed(this, 80);
        }
    };

    // --- 輸入來源追蹤（只為寫進 AiLog 的 stt 欄，見 AiLog.record）---
    /** 框裡的字是哪個辨識引擎聽來的；null＝手打的。 */
    private String voiceSource;
    /** 辨識完又動手改過字＝這筆語料不是純辨識結果，分析時要分開看。 */
    private boolean voiceTextEdited;
    /** 程式自己填字（接辨識結果／清空）時不算「手改」。 */
    private boolean settingTextInternally;

    private long defaultAccountId = -1;
    private long pendingDraftId = -1;
    /**
     * 現在框裡這段字「發生」的時間（見 {@link #BASE_TIME_EXTRA}）；0＝就是當下。
     *
     * 用欄位而不是每次去讀 getIntent()：本頁是 singleTop，從通知進來記完一筆後留在畫面上
     * 再按麥克風講一句時，intent 還是那個帶著通知時間的舊 intent——會把語音那筆也記成
     * 三天前。所以開語音時要清掉。
     */
    private long baseTimeMillis;
    /** 由桌面捷徑（ACTION_VOICE_INPUT）啟動＝可套用「完成後進 App」的收尾路由。 */
    private boolean launchedFromShortcut = false;
    /** 上面那條的返回鍵攔截；捷徑再次進來時要能改開關（見 onNewIntent）。 */
    private OnBackPressedCallback shortcutBackCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_ai_input);

        db = new DatabaseAdapter(this);
        db.open();

        defaultAccountId = getIntent().getLongExtra(ACCOUNT_ID_EXTRA, -1);

        applyWindowInsets(findViewById(R.id.ai_root));

        inputText = findViewById(R.id.ai_input_text);
        parseButton = findViewById(R.id.ai_parse_button);
        progress = findViewById(R.id.ai_progress);
        statusText = findViewById(R.id.ai_status);
        parseButton.setOnClickListener(v -> onParse());
        findViewById(R.id.ai_settings_button).setOnClickListener(v ->
                startActivity(new Intent(this, AiSettingsActivity.class)));
        findViewById(R.id.ai_notification_button).setOnClickListener(v -> {
            Intent i = new Intent(this, tw.tib.financisto.activity.NotificationListActivity.class);
            i.putExtra(tw.tib.financisto.activity.NotificationListActivity.EXTRA_PICK_FOR_TEMPLATE, true);
            startActivity(i);
        });
        voiceButton = findViewById(R.id.ai_voice_button);
        voiceLabel = findViewById(R.id.ai_voice_label);
        voiceCancelButton = findViewById(R.id.ai_voice_cancel);
        voiceRetryButton = findViewById(R.id.ai_voice_retry);
        // 閒置麥克風就顯示成動畫基準大小，開錄不會突然縮一下（2026-07-20 調校）
        voiceButton.setScaleX(MIC_BASE_SCALE);
        voiceButton.setScaleY(MIC_BASE_SCALE);
        voiceButton.setOnClickListener(v -> startVoice());
        // 長按麥克風＝進 AI 設定（與全 App 浮動鈕同手勢，改設定不必點來點去）
        voiceButton.setOnLongClickListener(v -> {
            v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            startActivity(new Intent(this, AiSettingsActivity.class));
            return true;
        });
        voiceCancelButton.setOnClickListener(v -> {
            if (speech != null) cancelSystemVoice(true);
            else cancelRecording();
        });
        voiceRetryButton.setOnClickListener(v -> {
            if (retryWav != null && !voiceWorking) {
                voiceRetryButton.setVisibility(View.GONE);
                java.io.File wav = retryWav;
                retryWav = null;
                processVoice(AiPreferences.load(this), wav);
            }
        });
        findViewById(R.id.ai_input_clear).setOnClickListener(v -> {
            settingTextInternally = true;
            inputText.setText("");
            settingTextInternally = false;
            voiceSource = null;             // 清空＝跟剛才那次辨識沒關係了
            voiceTextEdited = false;
            statusText.setText("");
            inputText.requestFocus();
        });
        // 只認「人動的字」：程式接辨識結果／清空都走 settingTextInternally 旗標繞過
        inputText.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                if (!settingTextInternally) voiceTextEdited = true;
            }
        });

        launchedFromShortcut = ACTION_VOICE_INPUT.equals(getIntent().getAction());

        // 捷徑啟動時攔返回鍵，才能把「返回＝回 App 主畫面」的收尾路由套上（見 finishAndRoute）。
        // 非捷徑（App 內啟動）不攔：預設 finish 就回到原本的呼叫畫面，本來就在 App 裡。
        // 一律註冊、用 enabled 開關：本頁可能先由 App 內啟動、之後才被桌面捷徑收回來
        // （onNewIntent），那時要能補開這個攔截。
        shortcutBackCallback = new OnBackPressedCallback(launchedFromShortcut) {
            @Override public void handleOnBackPressed() { finishAndRoute(false); }
        };
        getOnBackPressedDispatcher().addCallback(this, shortcutBackCallback);

        // 帶現成文字進來（通知直接記一筆）：填進框裡直接送解析，不碰麥克風
        String presetText = getIntent().getStringExtra(TEXT_EXTRA);
        if (savedInstanceState == null && !TextUtils.isEmpty(presetText)) {
            settingTextInternally = true;
            inputText.setText(presetText);
            settingTextInternally = false;
            voiceSource = getIntent().getStringExtra(TEXT_SOURCE_EXTRA);
            baseTimeMillis = getIntent().getLongExtra(BASE_TIME_EXTRA, 0);
            onParse();
            return;                     // 已經在解析了，不要再走下面的語音入口
        }

        // 麥克風入口 / 桌面捷徑進來的：直接開語音彈窗
        boolean startVoice = getIntent().getBooleanExtra(START_VOICE_EXTRA, false) || launchedFromShortcut;
        if (savedInstanceState == null && startVoice) {
            startVoice();
        }

        // 測試掛鉤（僅 debug）：帶 ai_test_text 就直接解析並寫進 AiLog，不彈任何 UI。
        // 給自動化模型/prompt 對照用——adb input 打不了中文，改用 intent 的 --es 傳 CJK。
        if (tw.tib.financisto.BuildConfig.DEBUG) {
            String testText = getIntent().getStringExtra("ai_test_text");
            if (!TextUtils.isEmpty(testText)) {
                runTestParse(testText);
            }
        }
    }

    /** debug 測試掛鉤：只跑解析 + 記 log，不預填、不啟動任何畫面。 */
    private void runTestParse(String text) {
        final AiPreferences prefs = AiPreferences.load(this);
        if (!prefs.isConfigured()) return;
        executor.execute(() -> {
            try {
                EntityContextBuilder ctx = EntityContextBuilder.build(db);
                // 標成 test：自動化灌進來的語料不該跟真實使用混在一起算
                new BookkeepingParser(prefs, ctx, getApplicationContext())
                        .inputSource("test").parse(text);
            } catch (Exception ignored) {}
        });
    }

    /**
     * 收尾。捷徑啟動且設定為「完成後進 App」時，導到 App 對應畫面而非回桌面：
     * completed＝交易列表(blotter, tab 1)、未完成＝主畫面(accounts, tab 0)。
     * 其餘情況（App 內啟動、或設定為回桌面）就單純 finish。
     */
    private void finishAndRoute(boolean completed) {
        if (launchedFromShortcut && AiPreferences.isShortcutEntersApp(this)) {
            Intent i = new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            i.putExtra(MainActivity.GO_TO_SCREEN, completed ? 1 : 0);
            startActivity(i);
        }
        finish();
    }

    /**
     * targetSdk 35+ 在 Android 15 起強制 edge-to-edge：不吃 insets 的話，內容會被
     * 畫到狀態列/ActionBar 底下（實機上表現為文字往上疊到標題列）。
     * 若 decor 已消化過 insets，這裡收到的就是 0，不會重複加 padding。
     */
    private void applyWindowInsets(View root) {
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, windowInsets) -> {
            Insets bars = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.ime());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
    }

    /**
     * 語音入口：雲端模式＝就地錄音（點麥克風開錄/完成，不疊視窗）；
     * 內建模式＝系統語音辨識服務，文字串流進輸入框（聽的中途再點＝提早收尾）。
     */
    private void startVoice() {
        if (speech != null) {
            speech.stop();
            return;
        }
        // 第一次用先看說明（含免費組合與隱私聲明）；按「開始使用」才接著錄
        if (!recording && AiIntroDialog.showIfFirstTime(this, this::startVoice)) return;
        // 講出來的是「現在」的事，不能沿用上一輪（可能來自通知）的時間
        baseTimeMillis = 0;
        AiPreferences prefs = AiPreferences.load(this);
        // 沒設 key 就別讓人對著麥克風講完才發現不能用——直接給引導
        if (!prefs.isConfigured() && !prefs.isCloudSttConfigured()) {
            promptToConfigure();
            return;
        }
        if (prefs.isCloudStt()) {
            toggleInlineVoice(prefs);
            return;
        }
        startSystemVoice();
    }

    /** 未設定 API key 時的引導：直接給「前往設定」與「說明」兩條路，不只是丟 toast。 */
    private void promptToConfigure() {
        new android.app.AlertDialog.Builder(this)
                .setTitle(R.string.ai_intro_title)
                .setMessage(R.string.ai_not_configured_detail)
                .setPositiveButton(R.string.ai_intro_open_settings, (d, w) ->
                        startActivity(new Intent(this, AiSettingsActivity.class)))
                .setNeutralButton(R.string.ai_intro_help, (d, w) -> AiIntroDialog.show(this))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // ---------------- 雲端模式：就地錄音（不疊視窗，2026-07-20 定案） ----------------

    /**
     * 點大麥克風的雲端行為：閒置→開錄（轉紅＋隨音量縮放＋計時）；錄音中→完成、送辨識/解析。
     * 辨識/解析中點了不動作。
     */
    private void toggleInlineVoice(AiPreferences prefs) {
        if (voiceWorking) return;
        if (recording) {
            finishRecording(prefs);
        } else {
            startInlineRecording(prefs);
        }
    }

    private void startInlineRecording(AiPreferences prefs) {
        if (!prefs.isCloudSttConfigured()) {
            Toast.makeText(this, R.string.ai_stt_not_configured, Toast.LENGTH_LONG).show();
            return;
        }
        if (!VoiceCaptureActivity.hasMicPermission(this)) {
            VoiceCaptureActivity.requestMicPermission(this, REQ_MIC_PERMISSION);
            return;
        }
        discardRetryWav();      // 開新錄音＝放棄上一段失敗保留的
        recWav = new java.io.File(getCacheDir(), "stt_" + System.currentTimeMillis() + ".wav");
        recorder = new WavAudioRecorder(recWav);
        try {
            recorder.start();
        } catch (java.io.IOException e) {
            Toast.makeText(this, getString(R.string.ai_failed, e.getMessage()), Toast.LENGTH_LONG).show();
            return;
        }
        recording = true;
        RecordCue.playStart();
        voiceButton.setSelected(true);          // 錄音中＝紅（btn_ai_mic_circle 的 state_selected）
        voiceCancelButton.setVisibility(View.VISIBLE);
        voiceRetryButton.setVisibility(View.GONE);
        statusText.setText("");
        recStartedAt = System.currentTimeMillis();
        recHandler.post(recTicker);
    }

    private void finishRecording(AiPreferences prefs) {
        stopRecordingUi();
        try {
            recorder.stop();
        } catch (java.io.IOException e) {
            Toast.makeText(this, getString(R.string.ai_failed, e.getMessage()), Toast.LENGTH_LONG).show();
            return;
        }
        processVoice(prefs, recWav);
    }

    private void cancelRecording() {
        stopRecordingUi();
        // recorder.cancel() 內部 join 錄音寫入執行緒（最多 3 秒），不能在主執行緒做——
        // 進設定/離開畫面時的「頓一下」就是這裡。UI 已復原，實際收尾丟獨立 thread
        // （不用 activity 的 executor：onDestroy 的 shutdownNow 會把任務砍掉、麥克風不停）。
        final WavAudioRecorder r = recorder;
        recorder = null;
        if (r != null) new Thread(r::cancel, "wav-cancel").start();
        statusText.setText("");
    }

    /** 收錄音狀態的共同 UI 復原（紅圈/縮放/取消鈕/計時 label）。 */
    private void stopRecordingUi() {
        recording = false;
        recPulse = MIC_BASE_SCALE;
        voiceButton.setSelected(false);
        voiceButton.setScaleX(MIC_BASE_SCALE);
        voiceButton.setScaleY(MIC_BASE_SCALE);
        voiceLabel.setText(R.string.ai_voice_tap_to_talk);
        voiceCancelButton.setVisibility(View.INVISIBLE);
    }

    /**
     * 錄好的 WAV 送後端：一次到位＝音檔直接進解析、轉寫進輸入框、直接預填表單；
     * 純轉寫＝文字回輸入框、走與標準路徑相同的自動送出。失敗保留錄音檔給「重試」
     * 重送同一段（長語句因網路失敗白講最傷）；重新點麥克風＝重講（丟掉保留檔）。
     */
    private void processVoice(AiPreferences prefs, java.io.File wav) {
        voiceWorking = true;
        setBusy(true);
        voiceButton.setEnabled(false);
        voiceButton.setAlpha(0.4f);
        final boolean direct = prefs.isDirectVoiceParse();
        statusText.setText(direct ? getString(R.string.ai_parsing) : getString(R.string.ai_rec_transcribing));
        executor.execute(() -> {
            try {
                if (direct) {
                    EntityContextBuilder ctx = EntityContextBuilder.build(db);
                    BookkeepingParser.AudioParseResult r =
                            new BookkeepingParser(prefs, ctx, getApplicationContext())
                                    .parseAudio(wav, false, null);
                    runOnUiThread(() -> {
                        finishVoiceWork();
                        wav.delete();
                        appendVoiceText(r.transcript);   // 轉寫留框：看得到聽成什麼、要改字重送也行
                        statusText.setText(R.string.ai_recognized);
                        launchPrefill(r.transaction, ctx);
                    });
                } else {
                    final String text = new SpeechTranscriber(prefs).transcribe(wav);
                    runOnUiThread(() -> {
                        finishVoiceWork();
                        wav.delete();
                        appendVoiceText(text);
                        if (AiPreferences.isAutoSend(this)) {
                            onParse();
                        } else {
                            statusText.setText("");
                            inputText.requestFocus();
                        }
                    });
                }
            } catch (final Exception e) {
                runOnUiThread(() -> {
                    finishVoiceWork();
                    statusText.setText(getString(R.string.ai_failed, e.getMessage()));
                    retryWav = wav;
                    voiceRetryButton.setVisibility(View.VISIBLE);
                });
            }
        });
    }

    private void finishVoiceWork() {
        voiceWorking = false;
        setBusy(false);
        voiceButton.setEnabled(true);
        voiceButton.setAlpha(1f);
    }

    private void discardRetryWav() {
        if (retryWav != null) {
            retryWav.delete();
            retryWav = null;
        }
        voiceRetryButton.setVisibility(View.GONE);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MIC_PERMISSION) {
            if (grantResults.length > 0
                    && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                startVoice();
            } else {
                Toast.makeText(this, R.string.ai_voice_need_mic, Toast.LENGTH_LONG).show();
            }
        }
    }

    // ---------------- 內建模式：系統語音辨識服務，串流進輸入框 ----------------

    private void startSystemVoice() {
        if (!SystemSpeech.isAvailable(this)) {
            Toast.makeText(this, R.string.ai_voice_unavailable, Toast.LENGTH_LONG).show();
            inputText.requestFocus();
            return;
        }
        // 系統規定呼叫端也要有錄音權限（實際錄音的是辨識服務）
        if (!VoiceCaptureActivity.hasMicPermission(this)) {
            VoiceCaptureActivity.requestMicPermission(this, REQ_MIC_PERMISSION);
            return;
        }
        discardRetryWav();
        speechBase = inputText.getText().toString().trim();
        speechRms = 0f;
        speech = new SystemSpeech(this, new SystemSpeech.Listener() {
            @Override public void onPartial(String text) { showSpeechText(text); }

            @Override public void onRms(float rmsdB) { speechRms = rmsdB; }

            @Override public void onDone(String text, int error) { onSystemVoiceDone(text, error); }
        });
        voiceButton.setSelected(true);          // 聽寫中＝紅（同雲端錄音中）
        voiceCancelButton.setVisibility(View.VISIBLE);
        statusText.setText("");
        recStartedAt = System.currentTimeMillis();
        recHandler.post(recTicker);
        speech.start("zh-TW", getString(R.string.ai_voice_prompt), SystemSpeech.accountVocab(db));
    }

    /** 串流中的暫定文字：接在開講前的內容後面，整段重畫（後面的修正會取代前面的暫定字）。 */
    private void showSpeechText(String text) {
        String combined = TextUtils.isEmpty(speechBase) ? text : speechBase + " " + text;
        settingTextInternally = true;
        inputText.setText(combined);
        settingTextInternally = false;
        inputText.setSelection(combined.length());
    }

    private void onSystemVoiceDone(String text, int error) {
        if (speech == null) return;     // 已被取消（cancelSystemVoice 先收掉才 cancel）
        endSystemVoice();
        if (!TextUtils.isEmpty(text)) {
            showSpeechText(text);
            voiceSource = AiPreferences.load(this).getSttLabel();
            if (AiPreferences.isAutoSend(this)) onParse();
            else inputText.requestFocus();
            return;
        }
        if (error == android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
            Toast.makeText(this, R.string.ai_voice_need_mic, Toast.LENGTH_LONG).show();
        } else if (error != 0) {
            Toast.makeText(this, R.string.ai_voice_nothing, Toast.LENGTH_SHORT).show();
        }
        inputText.requestFocus();
    }

    /**
     * 中途不聽了。restore＝使用者按取消：輸入框回到開講前；
     * 否則（離開畫面）講到哪留到哪，但不送解析。
     */
    private void cancelSystemVoice(boolean restore) {
        if (speech == null) return;
        SystemSpeech s = speech;
        endSystemVoice();       // 先收掉：cancel 觸發的 onDone 不再進 onSystemVoiceDone
        s.cancel();
        if (restore) {
            settingTextInternally = true;
            inputText.setText(speechBase);
            settingTextInternally = false;
            inputText.setSelection(speechBase.length());
        }
    }

    private void endSystemVoice() {
        if (speech == null) return;
        SystemSpeech s = speech;
        speech = null;
        stopRecordingUi();
        recHandler.post(s::destroy);    // 回呼裡不直接 destroy 自己
    }

    /** 把辨識到的文字接到輸入框現有內容後面（游標移到最後），永不覆蓋。 */
    private void appendVoiceText(String text) {
        if (TextUtils.isEmpty(text)) return;
        String existing = inputText.getText().toString();
        String combined = TextUtils.isEmpty(existing) ? text : existing + " " + text;
        voiceSource = AiPreferences.load(this).getSttLabel();
        settingTextInternally = true;
        inputText.setText(combined);
        settingTextInternally = false;
        inputText.setSelection(combined.length());
    }

    /**
     * 送去解析的這串字是怎麼來的（寫進 AiLog 的 stt 欄）。
     *
     * ⚠️ 這個方法只在**文字解析**路徑（onParse）用。音檔直解模式下框裡放的是模型回報的
     * 轉寫，使用者按「解析」重送＝走文字路徑、不是直解，但 voiceSource 仍是 direct:xxx
     * 標籤——不補標的話 log 裡兩者長得一模一樣，只能靠有沒有 transcript 欄分辨，
     * 拿 log 比較辨識引擎品質時會把重送的成績算進直解（2026-08-05 實例）。
     */
    private String currentInputSource() {
        if (voiceSource == null) return "typed";
        String source = voiceTextEdited ? voiceSource + "+edited" : voiceSource;
        return source.startsWith("direct:") ? source + "+resent" : source;
    }

    @Override
    protected void onResume() {
        super.onResume();
        AiPreferences prefs = AiPreferences.load(this);
        if (!prefs.isConfigured()) {
            statusText.setText(R.string.ai_not_configured);
        }
    }

    /**
     * 桌面捷徑／widget 再次進來（VoiceEntryActivity 帶 CLEAR_TOP 收回本頁）時走這裡。
     * 語意是「重新進入語音介面」——不是續接上一輪，所以把輸入框與狀態清乾淨再開錄，
     * 跟剛從桌面點進來一模一樣。
     */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);

        // 帶現成文字進來的（通知直接記一筆）：singleTop 下若剛好重用到本頁，也要照樣解析，
        // 不能默默什麼都不做
        String presetText = intent.getStringExtra(TEXT_EXTRA);
        if (!TextUtils.isEmpty(presetText)) {
            settingTextInternally = true;
            inputText.setText(presetText);
            settingTextInternally = false;
            voiceSource = intent.getStringExtra(TEXT_SOURCE_EXTRA);
            voiceTextEdited = false;
            baseTimeMillis = intent.getLongExtra(BASE_TIME_EXTRA, 0);
            onParse();
            return;
        }

        boolean fromShortcut = ACTION_VOICE_INPUT.equals(intent.getAction());
        if (!fromShortcut && !intent.getBooleanExtra(START_VOICE_EXTRA, false)) return;

        launchedFromShortcut = fromShortcut;
        shortcutBackCallback.setEnabled(fromShortcut);
        long acc = intent.getLongExtra(ACCOUNT_ID_EXTRA, -1);
        if (acc > 0) defaultAccountId = acc;

        if (recording) cancelRecording();      // 上一輪還在錄就先收掉，免得兩段疊在一起
        settingTextInternally = true;
        inputText.setText("");
        settingTextInternally = false;
        voiceSource = null;
        voiceTextEdited = false;
        statusText.setText("");
        retryWav = null;
        voiceRetryButton.setVisibility(View.GONE);

        startVoice();
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 離開畫面（點設定/返回/切走）時就取消錄音——不在背景偷錄，也切斷
        // 「設定→浮動鈕→又開一個錄音畫面」無限套娃的其中一環。
        if (recording) {
            cancelRecording();
        }
        cancelSystemVoice(false);       // 內建模式：停止收音，講到哪留到哪
    }

    private void onParse() {
        final String text = inputText.getText().toString().trim();
        final String source = currentInputSource();     // 要在丟進背景執行緒前先取
        if (TextUtils.isEmpty(text)) {
            Toast.makeText(this, R.string.ai_empty_input, Toast.LENGTH_SHORT).show();
            return;
        }
        final AiPreferences prefs = AiPreferences.load(this);
        if (!prefs.isConfigured()) {
            Toast.makeText(this, R.string.ai_not_configured, Toast.LENGTH_LONG).show();
            startActivity(new Intent(this, AiSettingsActivity.class));
            return;
        }

        setBusy(true);
        statusText.setText(R.string.ai_parsing);

        executor.execute(() -> {
            try {
                EntityContextBuilder ctx = EntityContextBuilder.build(db);
                BookkeepingParser parser = new BookkeepingParser(prefs, ctx, getApplicationContext())
                        .inputSource(source);
                ParsedTransaction result = parser.parse(text);
                runOnUiThread(() -> {
                    setBusy(false);
                    statusText.setText(R.string.ai_recognized);
                    launchPrefill(result, ctx);
                });
            } catch (final Exception e) {
                runOnUiThread(() -> {
                    setBusy(false);
                    statusText.setText(getString(R.string.ai_failed, e.getMessage()));
                });
            }
        });
    }

    /** 依解析出的型別，分派到對應的原生畫面。 */
    private void launchPrefill(ParsedTransaction t, EntityContextBuilder ctx) {
        long accountId = t.account.resolved() ? t.account.id
                : (ctx.validAccountIds.contains(defaultAccountId) ? defaultAccountId : 0);

        if (t.isBalance()) {
            launchBalanceAdjust(t, ctx, accountId);
        } else {
            launchDraftShuttle(t, ctx, accountId);
        }
    }

    /**
     * 把解析出的 splits 轉成 split 子交易（每份一筆）。金額不明的份直接略過。
     * 正負號依父交易型別（income 為正、其餘為負）；帳戶/日期等由 DB 的 insertSplits 從父補齊。
     */
    private List<Transaction> buildSplitChildren(ParsedTransaction t, EntityContextBuilder ctx, long accountId) {
        java.util.List<Transaction> children = new java.util.ArrayList<>();
        boolean income = t.isIncome();
        for (ParsedTransaction.Split s : t.splits) {
            if (s.amount == null) continue;                 // 金額不明＝湊不成有效份
            Transaction c = new Transaction();
            c.fromAccountId = accountId;
            long minor = toMinorUnits(s.amount, accountId, ctx);
            c.fromAmount = income ? minor : -minor;
            if (s.category.resolved()) c.categoryId = s.category.id;
            if (!TextUtils.isEmpty(s.note)) c.note = s.note;
            children.add(c);
        }
        return children;
    }

    /** 金額主單位 → minor units（依該帳戶幣別 scale；帳戶未知退 2）。 */
    private long toMinorUnits(double majorAmount, long accountId, EntityContextBuilder ctx) {
        int scale = accountId > 0 && ctx.accountScale.containsKey(accountId)
                ? ctx.accountScale.get(accountId) : 2;
        return Math.round(Math.abs(majorAmount) * Math.pow(10, scale));
    }

    /**
     * 「甲銀行剩下300」→ 原生的調整餘額模式：帶入目前餘額 + 講出來的新餘額，
     * 差額由 TransactionActivity 自己算。這條路不需要 draft row。
     */
    private void launchBalanceAdjust(ParsedTransaction t, EntityContextBuilder ctx, long accountId) {
        if (accountId <= 0) {
            statusText.setText(R.string.ai_balance_need_account);
            return;
        }
        Account account = db.getAccount(accountId);
        if (account == null) {
            statusText.setText(R.string.ai_balance_need_account);
            return;
        }
        Intent intent = new Intent(this, TransactionActivity.class);
        intent.putExtra(AbstractTransactionActivity.ACCOUNT_ID_EXTRA, accountId);
        intent.putExtra(TransactionActivity.CURRENT_BALANCE_EXTRA, account.totalAmount);
        putDateTimeIfSpoken(intent, t);
        Long newBalance = null;
        if (t.amount != null) {
            // 餘額可能是負的（如信用卡），這裡不取絕對值後硬給正號
            long minor = toMinorUnits(t.amount, accountId, ctx);
            newBalance = t.amount < 0 ? -minor : minor;
            intent.putExtra(TransactionActivity.NEW_BALANCE_EXTRA, (long) newBalance);
        }
        // 「剩下752其中80是早餐剩下的是食材」：各份分的是差額（新餘額 − 目前餘額），殘額份由 planner 補。
        // 沒報新餘額就算不出差額，分割放棄、退回單一分類。
        boolean splitApplied = false;
        if (newBalance != null && t.hasSplits()) {
            int scale = ctx.accountScale.containsKey(accountId) ? ctx.accountScale.get(accountId) : 2;
            splitApplied = AbstractTransactionActivity.putAiPrefillSplits(intent,
                    BalanceSplitPlanner.plan(t.splits, newBalance - account.totalAmount, scale));
        }
        // 「電子錢包剩下895，飲食買炸春捲」：balance 也可能講出用途——分類/備註/專案帶進表單
        // （有分割時分類由各份決定，頂層分類不帶）
        if (!splitApplied && t.category.resolved()) {
            intent.putExtra(AbstractTransactionActivity.AI_PREFILL_CATEGORY_ID_EXTRA, t.category.id);
        }
        if (!TextUtils.isEmpty(t.note)) {
            intent.putExtra(AbstractTransactionActivity.AI_PREFILL_NOTE_EXTRA, t.note);
        }
        if (t.project.resolved()) {
            intent.putExtra(AbstractTransactionActivity.AI_PREFILL_PROJECT_ID_EXTRA, t.project.id);
        }
        putLogRef(intent, t);
        startActivityForResult(intent, REQ_CONFIRM);
    }

    /** 帶上這次解析的 AiLog id：表單第一次畫好的樣子與最後存了什麼，都會掛回這句話。 */
    private static void putLogRef(Intent intent, ParsedTransaction t) {
        if (t.logRef == null) return;
        java.util.ArrayList<String> refs = new java.util.ArrayList<>();
        refs.add(t.logRef);
        intent.putStringArrayListExtra(AbstractTransactionActivity.AI_LOG_REFS_EXTRA, refs);
    }

    /**
     * expense / income / transfer：寫一筆 draft template，用 duplicate prefill 拉起
     * 原生編輯頁（繼承全部驗證/存檔），回來再刪 draft。
     */
    private void launchDraftShuttle(ParsedTransaction t, EntityContextBuilder ctx, long accountId) {
        Transaction draft = new Transaction();
        draft.isTemplate = 1;
        draft.dateTime = resolveDateTime(t);
        draft.fromAccountId = accountId;

        boolean isTransfer = t.isTransfer() && t.toAccount.resolved();
        if (isTransfer) {
            draft.toAccountId = t.toAccount.id;
        }

        // 專案/備註不受分割影響，先套
        if (t.project.resolved()) draft.projectId = t.project.id;
        if (!TextUtils.isEmpty(t.note)) draft.note = t.note;

        // 分割：一筆拆多個分類（只用於 expense/income，不用於 transfer）。有有效份就走 SPLIT 父交易。
        List<Transaction> splitChildren = (!isTransfer && t.hasSplits())
                ? buildSplitChildren(t, ctx, accountId) : null;

        if (splitChildren != null && !splitChildren.isEmpty()) {
            draft.categoryId = Category.SPLIT_CATEGORY_ID;
            draft.splits = splitChildren;
            long total = 0;
            for (Transaction c : splitChildren) total += c.fromAmount;
            draft.fromAmount = total;             // 父金額＝各份加總，保證 unsplit=0
        } else {
            if (t.amount != null) {
                long minor = toMinorUnits(t.amount, accountId, ctx);
                if (isTransfer) {
                    // 慣例（由真實資料驗證）：轉出為負、轉入為正
                    draft.fromAmount = -minor;
                    draft.toAmount = toMinorUnits(t.amount, draft.toAccountId, ctx);
                } else {
                    // 只有明確 income 才正號。⚠️ 不能用 isExpense()：type=transfer 但轉入帳戶
                    // 沒對到清單時會走到這裡（退成一般交易），isExpense() 為 false → 誤成收入號。
                    draft.fromAmount = t.isIncome() ? minor : -minor;
                }
            }
            if (t.category.resolved()) draft.categoryId = t.category.id;
        }

        try {
            pendingDraftId = db.insertOrUpdate(draft);
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.ai_failed, e.getMessage()), Toast.LENGTH_LONG).show();
            return;
        }

        Intent intent = new Intent(this,
                isTransfer ? TransferActivity.class : TransactionActivity.class);
        intent.putExtra(AbstractTransactionActivity.TRAN_ID_EXTRA, pendingDraftId);
        intent.putExtra(AbstractTransactionActivity.DUPLICATE_EXTRA, true);
        // 強制非 template（draft 本身是 template，不加這行會讓存出的正式交易也變 template）
        intent.putExtra(AbstractTransactionActivity.TEMPLATE_EXTRA, 0);
        putDateTimeIfSpoken(intent, t);
        putLogRef(intent, t);
        startActivityForResult(intent, REQ_CONFIRM);
    }

    /**
     * 交易時間：講出來的日期最優先，其次是這段文字本身的時間（{@link #BASE_TIME_EXTRA}，
     * 通知列表帶進來的通知時間），都沒有才是記帳的當下。
     */
    private long resolveDateTime(ParsedTransaction t) {
        Long spoken = t.resolveDateTimeMillis();
        if (spoken != null) return spoken;
        if (baseTimeMillis > 0) return baseTimeMillis;
        return System.currentTimeMillis();
    }

    /**
     * 有講日期/時間（或這段文字自帶時間）才帶 DATETIME_EXTRA。都沒有就不帶＝維持原本
     * 「用記帳當下時間」。
     * ⚠️ draft 自己的 dateTime 不夠用：duplicate prefill 會把它重設，只有這個 extra 壓得住
     * （見 AbstractTransactionActivity 的 isDuplicate 分支）。
     */
    private void putDateTimeIfSpoken(Intent intent, ParsedTransaction t) {
        Long spoken = t.resolveDateTimeMillis();
        if (spoken != null) {
            intent.putExtra(AbstractTransactionActivity.DATETIME_EXTRA, (long) spoken);
        }
        else if (baseTimeMillis > 0) {
            intent.putExtra(AbstractTransactionActivity.DATETIME_EXTRA, baseTimeMillis);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_CONFIRM) {
            cleanupDraft();
            if (resultCode == RESULT_OK) {
                Toast.makeText(this, R.string.ai_saved, Toast.LENGTH_SHORT).show();
                finishAndRoute(true);
            } else {
                // 使用者取消：留在本頁，可改字重試
                statusText.setText("");
                inputText.selectAll();
            }
        }
    }

    private void cleanupDraft() {
        if (pendingDraftId > 0) {
            try {
                db.deleteTransaction(pendingDraftId);
            } catch (Exception ignored) {}
            pendingDraftId = -1;
        }
    }

    private void setBusy(boolean busy) {
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
        parseButton.setEnabled(!busy);
        inputText.setEnabled(!busy);
    }

    @Override
    protected void onDestroy() {
        if (recording && recorder != null) {
            final WavAudioRecorder r = recorder;
            recorder = null;
            new Thread(r::cancel, "wav-cancel").start();   // 不在主執行緒 join
        }
        discardRetryWav();
        cleanupDraft();
        executor.shutdownNow();
        if (db != null) db.close();
        super.onDestroy();
    }
}
