package app.rafiqa.mobile;

import android.os.Bundle;

import com.getcapacitor.BridgeActivity;

import java.lang.ref.WeakReference;

public class MainActivity extends BridgeActivity {

    private static WeakReference<MainActivity> CURRENT = new WeakReference<>(null);

    public static MainActivity current() {
        return CURRENT.get();
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(CamSessionPlugin.class);
        super.onCreate(savedInstanceState);
        CURRENT = new WeakReference<>(this);
    }
}
