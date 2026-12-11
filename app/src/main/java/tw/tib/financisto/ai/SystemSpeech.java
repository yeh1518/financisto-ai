package tw.tib.financisto.ai;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import java.util.ArrayList;

/**
 * 「內建」語音：一輪系統預設語音辨識服務（{@link SpeechRecognizer}）的串流辨識。
 *
 * 用的是手機「預設語音辨識服務」設定指到的那個服務（多半是 Google，也可以是任何第三方
 * RecognitionService），講話中會不斷回傳目前為止的全文（partial results），呼叫端即時顯示。
 * 什麼時候算講完由該服務決定；下面帶的靜音長度只是建議值，服務可以不理。
 *
 * 一輪只會收到一次 {@link Listener#onDone}（正常結束、出錯、被取消都算）。
 * 出錯時若已經有暫定文字，就把它當成結果交出去：講了一半被服務切斷，講過的字不能丟。
 * 呼叫端需先取得 RECORD_AUDIO 權限；所有方法與回呼都在主執行緒。
 */
public final class SystemSpeech {

    public interface Listener {
        /** 這一輪目前為止聽到的全文（會被後續的修正取代）。 */
        void onPartial(String text);

        /** 音量（dB，大約 -2～10），給錄音動畫用。 */
        void onRms(float rmsdB);

        /**
         * 這一輪結束。text 非空＝有結果；空字串＝沒聽到內容（error 是
         * {@link SpeechRecognizer} 的錯誤碼，正常結束與被取消時為 0）。
         */
        void onDone(String text, int error);
    }

    private final SpeechRecognizer recognizer;
    private final Listener listener;
    private String partial = "";
    private boolean done;

    public static boolean isAvailable(Context c) {
        return SpeechRecognizer.isRecognitionAvailable(c);
    }

    public SystemSpeech(Context c, Listener l) {
        listener = l;
        recognizer = SpeechRecognizer.createSpeechRecognizer(c);
        recognizer.setRecognitionListener(new RecognitionListener() {
            @Override public void onReadyForSpeech(Bundle params) { }
            @Override public void onBeginningOfSpeech() { }
            @Override public void onRmsChanged(float rmsdB) { if (!done) listener.onRms(rmsdB); }
            @Override public void onBufferReceived(byte[] buffer) { }
            @Override public void onEndOfSpeech() { }
            @Override public void onEvent(int eventType, Bundle params) { }

            @Override public void onPartialResults(Bundle b) {
                String t = first(b);
                if (done || t.isEmpty()) return;
                partial = t;
                listener.onPartial(t);
            }

            @Override public void onResults(Bundle b) {
                String t = first(b);
                finish(t.isEmpty() ? partial : t, 0);
            }

            @Override public void onError(int error) {
                finish(partial, partial.isEmpty() ? error : 0);
            }
        });
    }

    /**
     * 帳戶名稱做成辨識服務的偏好詞彙：帳戶是一定要照名字講的，分類則是描述消費、由模型判斷，不必放。
     * 名稱照講出來的樣子整理：去掉括號（「(旅遊基金)」講成「旅遊基金」）；
     * 帶連字號的另補前後倒過來的講法（「乙銀行信用卡-配偶」也會講成「配偶乙銀行信用卡」）。
     */
    public static ArrayList<String> accountVocab(tw.tib.financisto.db.DatabaseAdapter db) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        try {
            for (tw.tib.financisto.model.Account a : db.getAllAccountsList()) {
                if (!a.isActive || a.title == null) continue;
                String t = a.title.replaceAll("[()（）\\[\\]【】]", "").trim();
                if (t.isEmpty()) continue;
                String[] parts = t.split("\\s*-\\s*");
                if (parts.length == 2 && !parts[0].isEmpty() && !parts[1].isEmpty()) {
                    out.add(parts[0] + parts[1]);
                    out.add(parts[1] + parts[0]);
                } else {
                    out.add(t);
                }
            }
        } catch (Exception ignored) {
            // 取不到帳戶就不帶詞彙，辨識照常
        }
        return new ArrayList<>(out);
    }

    /** vocab：偏好詞彙（可為 null）；服務支援就會偏向這些詞，不支援就忽略。 */
    public void start(String language, String prompt, ArrayList<String> vocab) {
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, language);
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        if (prompt != null) i.putExtra(RecognizerIntent.EXTRA_PROMPT, prompt);
        // 標準參數（API 33 起定義）；只是 intent 裡的一個鍵，舊系統的服務不認得就略過
        if (vocab != null && !vocab.isEmpty()) i.putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, vocab);
        // 建議值：停頓思考 5 秒內不要切。服務可以不理（停止條件由服務自己的設定決定）。
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 6000);
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 5000);
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 5000);
        recognizer.startListening(i);
    }

    /** 講完了：請服務收尾，結果之後從 onDone 回來。 */
    public void stop() {
        if (!done) recognizer.stopListening();
    }

    /** 放棄這一輪：立刻以「被取消」結束（text 帶目前的暫定文字，要不要用由呼叫端決定）。 */
    public void cancel() {
        if (done) return;
        recognizer.cancel();
        finish(partial, 0);
    }

    /** 用完一定要呼叫（釋放與服務的連線）。 */
    public void destroy() {
        done = true;
        recognizer.destroy();
    }

    private void finish(String text, int error) {
        if (done) return;
        done = true;
        listener.onDone(text == null ? "" : text, error);
    }

    private static String first(Bundle b) {
        if (b == null) return "";
        ArrayList<String> l = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        return l == null || l.isEmpty() || l.get(0) == null ? "" : l.get(0).trim();
    }
}
