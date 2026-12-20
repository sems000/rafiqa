package app.rafiqa.mobile;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/**
 * النسخة الاحتياطية للصور من ناحية الصفحة: تشغيل، إيقاف مؤقت، متابعة، والحالة.
 * الصفحة بتبعت بيانات الدخول والسيرفر، والباقي بيحصل في الخلفية.
 */
@CapacitorPlugin(name = "GalleryBackup")
public class GalleryBackupPlugin extends Plugin {

    @PluginMethod
    public void start(PluginCall call) {
        String url = call.getString("supabaseUrl");
        String apiKey = call.getString("apiKey");
        String userId = call.getString("userId");
        String accessToken = call.getString("accessToken");
        String refreshToken = call.getString("refreshToken");
        if (url == null || apiKey == null || userId == null || accessToken == null) {
            call.reject("backup_missing_args");
            return;
        }
        GalleryUploader.saveConfig(getContext(), url, apiKey, userId, accessToken, refreshToken, true);
        GalleryUploader.get(getContext()).start();
        resolveStatus(call);
    }

    @PluginMethod
    public void pause(PluginCall call) {
        GalleryUploader.setEnabled(getContext(), false);
        GalleryUploader.get(getContext()).stop();
        resolveStatus(call);
    }

    @PluginMethod
    public void resume(PluginCall call) {
        GalleryUploader.setEnabled(getContext(), true);
        GalleryUploader.get(getContext()).start();
        resolveStatus(call);
    }

    @PluginMethod
    public void status(PluginCall call) {
        resolveStatus(call);
    }

    private void resolveStatus(PluginCall call) {
        try {
            call.resolve(new JSObject(GalleryUploader.get(getContext()).status().toString()));
        } catch (Exception e) {
            call.reject("status_failed");
        }
    }
}
