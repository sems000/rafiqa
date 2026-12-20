package app.rafiqa.mobile;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Build;

import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

/**
 * إذن الصور. التطبيق بيطلبه وقت ما المستخدم يفتح المعرض، مش وقت التشغيل،
 * والرفض مش بيمنع اختيار صورة واحدة من منتقي النظام.
 */
@CapacitorPlugin(
    name = "MediaPerm",
    permissions = {
        @Permission(alias = "images", strings = { Manifest.permission.READ_MEDIA_IMAGES }),
        @Permission(alias = "videos", strings = { Manifest.permission.READ_MEDIA_VIDEO }),
        @Permission(alias = "storage", strings = { Manifest.permission.READ_EXTERNAL_STORAGE })
    }
)
public class MediaPermPlugin extends Plugin {

    private static final String PARTIAL = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED";

    private String alias() {
        return Build.VERSION.SDK_INT >= 33 ? "images" : "storage";
    }

    /** أندرويد 14: المستخدم سمح بصور مختارة بس، مش المكتبة كلها. */
    private boolean partialOnly() {
        if (Build.VERSION.SDK_INT < 34) return false;
        boolean selected = getContext().checkSelfPermission(PARTIAL) == PackageManager.PERMISSION_GRANTED;
        boolean all = getContext().checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED;
        return selected && !all;
    }

    private String stateNow() {
        if (getPermissionState(alias()) == PermissionState.GRANTED) return "granted";
        if (partialOnly()) return "partial";
        return "denied";
    }

    private void reply(PluginCall call) {
        JSObject o = new JSObject();
        o.put("state", stateNow());
        o.put("sdk", Build.VERSION.SDK_INT);
        call.resolve(o);
    }

    @PluginMethod
    public void state(PluginCall call) {
        reply(call);
    }

    @PluginMethod
    public void ask(PluginCall call) {
        if (getPermissionState(alias()) == PermissionState.GRANTED || partialOnly()) {
            // الصور تمام. الفيديوهات إحنا بنسأل عنها كمان، ولو رفضها بنكمل بالصور بس.
            if (Build.VERSION.SDK_INT >= 33 && getPermissionState("videos") != PermissionState.GRANTED) {
                requestPermissionForAlias("videos", call, "permCallback");
                return;
            }
            reply(call);
            return;
        }
        requestPermissionForAlias(alias(), call, "permCallback");
    }

    @PermissionCallback
    private void permCallback(PluginCall call) {
        reply(call);
    }
}
