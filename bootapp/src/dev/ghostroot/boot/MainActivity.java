package dev.ghostroot.boot;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

public class MainActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (GhostBoot.prepareKey(getFilesDir().getAbsolutePath()) == null)
            Log.i("GhostBoot", "no adbkey yet (push it to the app files dir)");
        startService(new Intent(this, HoldService.class));
        finish();
    }
}
