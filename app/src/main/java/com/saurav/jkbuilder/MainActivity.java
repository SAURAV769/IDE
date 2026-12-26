package com.saurav.jkbuilder;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.text.method.ScrollingMovementMethod;
import android.view.View;
import android.widget.*;

import java.io.File;

public class MainActivity extends Activity {
    private EditText pathInput;
    private TextView logView;
    private Button buildBtn;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (Build.VERSION.SDK_INT >= 23 &&
                checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(32, 32, 32, 32);

        TextView hint = new TextView(this);
        hint.setText("Project folder (isme AndroidManifest.xml, src/, res/ hona chahiye):");
        root.addView(hint);

        pathInput = new EditText(this);
        pathInput.setText("/storage/emulated/0/HelloJK/HelloJK");
        pathInput.setSingleLine(true);
        root.addView(pathInput);

        buildBtn = new Button(this);
        buildBtn.setText("BUILD APK");
        buildBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startBuild(); }
        });
        root.addView(buildBtn);

        logView = new TextView(this);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextSize(12);
        logView.setMovementMethod(new ScrollingMovementMethod());
        ScrollView sv = new ScrollView(this);
        sv.addView(logView);
        root.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1f));

        setContentView(root);
    }

    private void log(final String s) {
        runOnUiThread(new Runnable() {
            @Override public void run() { logView.append(s + "\n"); }
        });
    }

    private void startBuild() {
        final File project = new File(pathInput.getText().toString().trim());
        logView.setText("");
        buildBtn.setEnabled(false);
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    BuildEngine engine = new BuildEngine(MainActivity.this, project, new BuildEngine.Logger() {
                        @Override public void log(String m) { MainActivity.this.log(m); }
                    });
                    File apk = engine.build();
                    log("\n✅ APK ready: " + apk.getAbsolutePath());
                } catch (Throwable t) {
                    log("\n❌ Build failed: " + t);
                } finally {
                    runOnUiThread(new Runnable() {
                        @Override public void run() { buildBtn.setEnabled(true); }
                    });
                }
            }
        }).start();
    }
}
