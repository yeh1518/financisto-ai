package tw.tib.financisto.ai;

import android.app.Activity;
import android.app.AlertDialog;
import android.text.TextUtils;
import android.util.TypedValue;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import java.util.function.Consumer;

import tw.tib.financisto.R;

/**
 * 「內建」語音的小對話框版：沒有輸入框可以串流的地方（交易頁的補充語音）用。
 * 講話中文字即時顯示在框裡；「完成」＝提早收尾，「取消」＝丟掉。聽到內容才回呼 onText。
 * 呼叫端需先取得 RECORD_AUDIO 權限。
 */
public final class SystemSpeechDialog {
    private SystemSpeechDialog() {}

    /** vocab：偏好詞彙（帳戶名稱，見 {@link SystemSpeech#accountVocab}），可為 null。 */
    public static void show(Activity a, String prompt, java.util.ArrayList<String> vocab, Consumer<String> onText) {
        if (!SystemSpeech.isAvailable(a)) {
            Toast.makeText(a, R.string.ai_voice_unavailable, Toast.LENGTH_LONG).show();
            return;
        }
        float dp = a.getResources().getDisplayMetrics().density;
        TextView text = new TextView(a);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        text.setMinHeight((int) (96 * dp));
        text.setPadding((int) (24 * dp), (int) (12 * dp), (int) (24 * dp), (int) (12 * dp));
        text.setHint(R.string.ai_voice_listening);

        final SystemSpeech[] holder = new SystemSpeech[1];
        AlertDialog dialog = new AlertDialog.Builder(a)
                .setTitle(prompt)
                .setView(text)
                .setPositiveButton(R.string.ai_voice_done, null)      // 點了不關，等結果
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dialog.setCanceledOnTouchOutside(false);

        SystemSpeech speech = new SystemSpeech(a, new SystemSpeech.Listener() {
            @Override public void onPartial(String t) { text.setText(t); }

            @Override public void onRms(float rmsdB) { }

            @Override public void onDone(String t, int error) {
                if (!dialog.isShowing()) return;        // 已取消
                dialog.dismiss();
                if (!TextUtils.isEmpty(t)) onText.accept(t);
                else if (error == android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
                    Toast.makeText(a, R.string.ai_voice_need_mic, Toast.LENGTH_LONG).show();
                else Toast.makeText(a, R.string.ai_voice_nothing, Toast.LENGTH_SHORT).show();
            }
        });
        holder[0] = speech;
        // 取消、返回鍵、畫面被關：一律丟掉這一輪並釋放
        dialog.setOnDismissListener(d -> {
            SystemSpeech s = holder[0];
            holder[0] = null;
            if (s != null) {
                s.cancel();
                text.post(s::destroy);
            }
        });
        dialog.setOnShowListener(d -> {
            Button done = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            done.setOnClickListener(v -> {
                done.setEnabled(false);
                speech.stop();
            });
        });
        dialog.show();
        speech.start("zh-TW", prompt, vocab);
    }
}
