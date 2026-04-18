package com.kidstutor.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Voice Bug Fix (Android 10-14):
 *
 * Root cause: ERROR_INSUFFICIENT_PERMISSIONS (code 9) even when RECORD_AUDIO is granted.
 *
 * Why it happens:
 *   1. Android 11+: Missing <queries> in manifest prevents SpeechRecognizer from
 *      discovering the recognition service (fixed in AndroidManifest.xml)
 *   2. Android 10+: createSpeechRecognizer() binds to Google Search process.
 *      AppOps blocks cross-process microphone access. YOUR app has permission
 *      but GOOGLE'S process does not inherit it.
 *   3. Android 13+: createOnDeviceSpeechRecognizer() runs in-process, fully bypasses this.
 *
 * Three-layer fallback:
 *   A. Android 13+: createOnDeviceSpeechRecognizer() — in-process, always works
 *   B. Android 10-12: createSpeechRecognizer() — may work on many devices
 *   C. Any ERROR_INSUFFICIENT_PERMISSIONS → auto-fallback to Intent recognition
 *      Intent launches Google's own Activity which handles mic permissions internally
 */
public class MainActivity extends Activity {

    private WebView webView;
    private TextToSpeech tts;
    private SpeechRecognizer speechRecognizer;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private boolean ttsReady = false;
    private String currentLang = "zh-CN";

    private static final int PERM_AUDIO_CODE    = 100;
    private static final int SPEECH_INTENT_CODE = 101;

    // ── JS Bridge ──────────────────────────────────────────────────────────
    private class AndroidBridge {

        @JavascriptInterface
        public void speak(String text, String lang) {
            if (!ttsReady || text == null || text.isEmpty()) return;
            mainHandler.post(() -> {
                Locale locale = langToLocale(lang);
                int res = tts.setLanguage(locale);
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(Locale.CHINESE);
                }
                tts.setSpeechRate(0.92f);
                tts.setPitch(1.05f);
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "TTS_" + System.currentTimeMillis());
            });
        }

        @JavascriptInterface
        public void stopSpeak() {
            mainHandler.post(() -> {
                if (tts != null) tts.stop();
                notifyJS("onTtsStopped", "");
            });
        }

        @JavascriptInterface
        public void startListening(String lang) {
            currentLang = (lang != null) ? lang : "zh-CN";
            mainHandler.post(() -> doStartListening(currentLang));
        }

        @JavascriptInterface
        public void stopListening() {
            mainHandler.post(() -> {
                if (speechRecognizer != null) {
                    try { speechRecognizer.stopListening(); } catch (Exception ignore) {}
                }
            });
        }

        @JavascriptInterface
        public boolean isTtsSupported() { return ttsReady; }

        @JavascriptInterface
        public boolean isSttSupported() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return true;
            return SpeechRecognizer.isRecognitionAvailable(MainActivity.this);
        }
    }

    // ── Core: Start listening with three-layer fallback ────────────────────
    private void doStartListening(String lang) {

        // Step 1: Check / request permission
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, PERM_AUDIO_CODE);
            // Wait for onRequestPermissionsResult, don't show error yet
            return;
        }

        // Step 2: Choose recognizer type
        destroyRecognizer();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Android 13+: on-device in-process recognition — no cross-process permission issue
            if (SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
                speechRecognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(this);
            } else {
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
            }
        } else if (SpeechRecognizer.isRecognitionAvailable(this)) {
            // Android 10-12: system recognizer (may hit AppOps issue)
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
        } else {
            // No recognizer service found — jump straight to Intent
            launchIntentRecognition(lang);
            return;
        }

        // Step 3: Bind listener
        speechRecognizer.setRecognitionListener(new RecognitionListener() {
            @Override public void onReadyForSpeech(Bundle p)  { notifyJS("onSpeechReady", ""); }
            @Override public void onBeginningOfSpeech()        { notifyJS("onSpeechStart", ""); }
            @Override public void onEndOfSpeech()              { notifyJS("onSpeechEnd", ""); }
            @Override public void onBufferReceived(byte[] b)   {}
            @Override public void onEvent(int t, Bundle p)     {}

            @Override public void onRmsChanged(float rms) {
                int vol = (int) Math.max(0, Math.min(100, (rms + 2) * 8));
                notifyJS("onSpeechVolume", String.valueOf(vol));
            }

            @Override public void onResults(Bundle results) {
                ArrayList<String> matches =
                        results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (matches != null && !matches.isEmpty()) {
                    notifyJS("onSpeechResult", matches.get(0));
                } else {
                    notifyJS("onSpeechError", "未识别到内容，请重试");
                }
            }

            @Override public void onPartialResults(Bundle partial) {
                ArrayList<String> p =
                        partial.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (p != null && !p.isEmpty()) {
                    notifyJS("onSpeechPartial", p.get(0));
                }
            }

            @Override public void onError(int error) {
                // ─── KEY FIX: AppOps cross-process permission block ───────────
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    // Auto-fallback to Intent recognition (always has permission)
                    mainHandler.post(() -> launchIntentRecognition(lang));
                    return;
                }
                // Auto-retry for transient errors
                if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_CLIENT) {
                    destroyRecognizer();
                    mainHandler.postDelayed(() -> doStartListening(lang), 300);
                    return;
                }
                String msg;
                switch (error) {
                    case SpeechRecognizer.ERROR_NO_MATCH:       msg = "没有听清楚，请重试 🎤"; break;
                    case SpeechRecognizer.ERROR_SPEECH_TIMEOUT: msg = "超时了，请再说一次"; break;
                    case SpeechRecognizer.ERROR_NETWORK:
                    case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:msg = "网络不稳定，请检查网络"; break;
                    case SpeechRecognizer.ERROR_AUDIO:          msg = "录音设备出错，请重试"; break;
                    default: msg = "识别出错 (code " + error + ")";
                }
                notifyJS("onSpeechError", msg);
            }
        });

        // Step 4: Start listening
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, langToLocale(lang).toString());
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, langToLocale(lang).toString());
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 300L);
        intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L);
        intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());

        try {
            speechRecognizer.startListening(intent);
        } catch (Exception e) {
            // Any start exception → Intent fallback
            launchIntentRecognition(lang);
        }
    }

    /**
     * Intent fallback: launches the system speech recognition dialog.
     * Google's own Activity handles microphone permissions internally.
     * Works on ALL Android versions regardless of AppOps policy.
     */
    private void launchIntentRecognition(String lang) {
        notifyJS("onSpeechReady", "");
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, langToLocale(lang).toString());
        intent.putExtra(RecognizerIntent.EXTRA_PROMPT,
                "en-US".equals(lang) ? "Speak now..." : "请说话...");
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        try {
            startActivityForResult(intent, SPEECH_INTENT_CODE);
        } catch (Exception e) {
            notifyJS("onSpeechError", "设备暂不支持语音识别，请使用文字输入");
        }
    }

    private void destroyRecognizer() {
        if (speechRecognizer != null) {
            try { speechRecognizer.cancel(); } catch (Exception ignore) {}
            try { speechRecognizer.destroy(); } catch (Exception ignore) {}
            speechRecognizer = null;
        }
    }

    // ── Lifecycle ──────────────────────────────────────────────────────────
    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            Window w = getWindow();
            w.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.setStatusBarColor(Color.parseColor("#FFF8E7"));
        }

        // Request mic permission on first launch
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, PERM_AUDIO_CODE);
        }

        // Init TTS
        tts = new TextToSpeech(this, status -> {
            if (status == TextToSpeech.SUCCESS) {
                ttsReady = true;
                tts.setLanguage(Locale.CHINESE);
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String id) { notifyJS("onTtsStarted", ""); }
                    @Override public void onDone(String id)  { notifyJS("onTtsStopped", ""); }
                    @Override public void onError(String id) { notifyJS("onTtsStopped", ""); }
                });
                notifyJS("onTtsReady", "true");
            }
        });

        // Init WebView
        webView = new WebView(this);
        setContentView(webView);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidTutor");
        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                request.grant(request.getResources());
            }
        });

        webView.loadUrl("file:///android_asset/index.html");
    }

    // ── Permission result: retry after grant ───────────────────────────────
    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (code == PERM_AUDIO_CODE) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
                // Granted → notify JS to retry
                notifyJS("onPermissionGranted", "audio");
            } else {
                boolean canAskAgain = shouldShowRequestPermissionRationale(
                        Manifest.permission.RECORD_AUDIO);
                if (!canAskAgain) {
                    // Permanently denied → guide to settings
                    notifyJS("onSpeechError",
                            "麦克风权限已被永久拒绝。请进入【手机设置 → 应用 → 学习乐园 → 权限 → 麦克风】手动开启");
                    Toast.makeText(this, "请在系统设置中为学习乐园开启麦克风权限",
                            Toast.LENGTH_LONG).show();
                } else {
                    notifyJS("onSpeechError", "需要麦克风权限才能使用语音功能");
                }
            }
        }
    }

    // ── Intent recognition result ──────────────────────────────────────────
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == SPEECH_INTENT_CODE) {
            if (resultCode == RESULT_OK && data != null) {
                ArrayList<String> results =
                        data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                if (results != null && !results.isEmpty()) {
                    notifyJS("onSpeechResult", results.get(0));
                } else {
                    notifyJS("onSpeechError", "没有识别到内容，请重试");
                }
            } else {
                notifyJS("onSpeechEnd", ""); // user cancelled
            }
        }
    }

    // ── Helpers ────────────────────────────────────────────────────────────
    private Locale langToLocale(String lang) {
        if (lang == null) return Locale.CHINESE;
        switch (lang) {
            case "en-US": return Locale.US;
            case "en-GB": return Locale.UK;
            case "ja-JP": return Locale.JAPAN;
            case "ko-KR": return Locale.KOREA;
            case "fr-FR": return Locale.FRANCE;
            case "de-DE": return Locale.GERMANY;
            default:      return Locale.CHINESE;
        }
    }

    private void notifyJS(final String callback, final String data) {
        mainHandler.post(() -> {
            if (webView != null) {
                String escaped = data
                        .replace("\\", "\\\\")
                        .replace("'", "\\'")
                        .replace("\n", "\\n")
                        .replace("\r", "");
                webView.evaluateJavascript(
                        "if(typeof " + callback + "==='function')" + callback + "('" + escaped + "');",
                        null);
            }
        });
    }

    @Override public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    @Override protected void onPause() {
        super.onPause();
        if (webView != null) webView.onPause();
        if (tts != null) tts.stop();
        destroyRecognizer();
    }

    @Override protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
    }

    @Override protected void onDestroy() {
        destroyRecognizer();
        if (tts != null) { tts.stop(); tts.shutdown(); tts = null; }
        if (webView != null) { webView.destroy(); webView = null; }
        super.onDestroy();
    }
}
