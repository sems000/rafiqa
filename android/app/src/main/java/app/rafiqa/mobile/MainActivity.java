package app.rafiqa.mobile;

import android.os.Bundle;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(CamSessionPlugin.class);
        registerPlugin(MediaPermPlugin.class);
        registerPlugin(GalleryBackupPlugin.class);
        super.onCreate(savedInstanceState);
    }
}
