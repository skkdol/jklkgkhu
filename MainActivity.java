package com.skk.manga;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {
    private static final int REQ_CAPTURE = 1;
    private EditText keyInput, modelInput;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        SharedPreferences prefs = getSharedPreferences("cfg", MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad * 3, pad, pad);

        TextView help = new TextView(this);
        help.setText("1. Gemini API 키를 붙여넣기\n2. 시작 누르기 (화면 공유는 '전체 화면' 선택)\n"
                + "3. 만화를 열고 잠깐 멈추면 번역됩니다\n\n번 버튼: 짧게 = 켜기/끄기, 길게 = 종료");
        root.addView(help);

        keyInput = new EditText(this);
        keyInput.setHint("Gemini API 키");
        keyInput.setSingleLine(true);
        keyInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        keyInput.setText(prefs.getString("key", ""));
        root.addView(keyInput);

        modelInput = new EditText(this);
        modelInput.setSingleLine(true);
        modelInput.setText(prefs.getString("model", "gemini-3.1-flash-lite"));
        root.addView(modelInput);

        Button start = new Button(this);
        start.setText("시작");
        start.setOnClickListener(v -> start());
        root.addView(start);
        setContentView(root);

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
        }
    }

    private void start() {
        String key = keyInput.getText().toString().trim();
        String model = modelInput.getText().toString().trim();
        if (key.isEmpty() || model.isEmpty()) {
            Toast.makeText(this, "API 키와 모델 이름을 입력하세요", Toast.LENGTH_SHORT).show();
            return;
        }
        getSharedPreferences("cfg", MODE_PRIVATE).edit()
                .putString("key", key).putString("model", model).apply();

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "'다른 앱 위에 표시'를 허용한 뒤 다시 시작을 누르세요", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
            return;
        }
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (request == REQ_CAPTURE && result == RESULT_OK && data != null) {
            Intent service = new Intent(this, CaptureService.class)
                    .putExtra("code", result).putExtra("data", data);
            startForegroundService(service);
            moveTaskToBack(true);
        }
    }
}
