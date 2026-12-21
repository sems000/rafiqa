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
 * إذن الصور والفيديوهات. التطبيق بيطلبه وقت ما المستخدم يفتح المعرض، مش وقت التشغيل،
 * والرفض مش بيمنع اختيار صورة واحدة من منتقي النظام.
 *
 * من أندرويد 13 الصور والفيديوهات إذنين منفصلين، وبنطلبهم واحد ورا التاني وبنرجّع
 * حالة كل واحد فيهم، عشان التطبيق يقدر يقول للمستخدم إن الفيديوهات مش مسموح بيها
 * بدل ما يسكت ويعدي.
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

    private boolean newMedia() {
        return Build.VERSION.SDK_INT >= 33;
    }

    private String alias() {
        return newMedia() ? "images" : "storage";
    }

    /** أندرويد 14: المستخدم سمح بصور مختارة بس، مش المكتبة كلها. */
    private boolean partialOnly() {
        if (Build.VERSION.SDK_INT < 34) return false;
        boolean selected = getContext().checkSelfPermission(PARTIAL) == PackageManager.PERMISSION_GRANTED;
        boolean all = getContext().checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED;
        return selected && !all;
    }

    /** الفيديو: من أندرويد 13 إذن لوحده، وقبله بيغطيه إذن التخزين. */
    private boolean videoGranted() {
        if (!newMedia()) {
            return getContext().checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
        }
        return getContext().checkSelfPermission(Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED;
    }

    /** مرفوض نهائيًا: مفيش نافذة تظهر تاني، والحل إعدادات التطبيق. */
    private boolean videoBlocked() {
        if (!newMedia() || videoGranted()) return false;
        try {
            return !getActivity().shouldShowRequestPermissionRationale(Manifest.permission.READ_MEDIA_VIDEO);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean imagesBlocked() {
        if (getPermissionState(alias()) == PermissionState.GRANTED || partialOnly()) return false;
        try {
            String perm = newMedia() ? Manifest.permission.READ_MEDIA_IMAGES : Manifest.permission.READ_EXTERNAL_STORAGE;
            return !getActivity().shouldShowRequestPermissionRationale(perm);
        } catch (Exception e) {
            return false;
        }
    }

    private String stateNow() {
        if (getPermissionState(alias()) == PermissionState.GRANTED) return "granted";
        if (partialOnly()) return "partial";
        if (imagesBlocked()) return "blocked";
        return "denied";
    }

    private String videoStateNow() {
        if (videoGranted()) return "granted";
        if (videoBlocked()) return "blocked";
        return "denied";
    }

    private void reply(PluginCall call) {
        JSObject o = new JSObject();
        o.put("state", stateNow());
        o.put("video", videoStateNow());
        o.put("sdk", Build.VERSION.SDK_INT);
        call.resolve(o);
    }

    @PluginMethod
    public void state(PluginCall call) {
        reply(call);
    }

    /**
     * بيطلب الصور الأول. بعد ما المستخدم يرد، بيكمل ويطلب الفيديوهات لو لسه مسموحاش،
     * وبعدها بيرجّع الحالتين. الفيديوهات مرفوضة = الصور تفضل شغالة زي ما هي.
     */
    @PluginMethod
    public void ask(PluginCall call) {
        if (newMedia()) {
            if (getPermissionState("images") != PermissionState.GRANTED && !partialOnly()) {
                requestPermissionForAlias("images", call, "afterImages");
                return;
            }
            if (!videoGranted()) {
                requestPermissionForAlias("videos", call, "afterVideos");
                return;
            }
            reply(call);
            return;
        }
        if (getPermissionState("storage") != PermissionState.GRANTED) {
            requestPermissionForAlias("storage", call, "afterStorage");
            return;
        }
        reply(call);
    }

    /** طلب إذن الفيديوهات لوحده، من غير ما يلمس إذن الصور. */
    @PluginMethod
    public void askVideos(PluginCall call) {
        if (!newMedia() || videoGranted()) {
            reply(call);
            return;
        }
        requestPermissionForAlias("videos", call, "afterVideos");
    }

    @PermissionCallback
    private void afterImages(PluginCall call) {
        if (newMedia() && !videoGranted()) {
            requestPermissionForAlias("videos", call, "afterVideos");
            return;
        }
        reply(call);
    }

    @PermissionCallback
    private void afterVideos(PluginCall call) {
        reply(call);
    }

    @PermissionCallback
    private void afterStorage(PluginCall call) {
        reply(call);
    }
}
