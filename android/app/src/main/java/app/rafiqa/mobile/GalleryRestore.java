package app.rafiqa.mobile;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/**
 * استعادة ملف من النسخة الاحتياطية. السيرفر بيجيب الأجزاء من تيليجرام وبيبعتهم
 * ملف واحد، وهنا بنكتبه في التنزيلات ونتأكد إن البصمة زي ما هي. لو مش زيها،
 * الملف بيتمسح ومش بنسيب حاجة ناقصة على الموبايل.
 */
final class GalleryRestore {

    static String restore(Context ctx, String token, String mediaId, String path, String expectSha) throws Exception {
        if (GalleryUploader.endpoint().length() == 0) throw new Exception("no_endpoint");
        URL u = new URL(GalleryUploader.endpoint() + "/file?media_id=" + mediaId);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("User-Agent", "Rafiq/1.0 (Android)");
        int code = c.getResponseCode();
        if (code == 401) throw new Exception("bad_token");
        if (code == 404) throw new Exception("not_found");
        if (code == 409) throw new Exception("no_parts");
        if (code < 200 || code >= 300) throw new Exception("restore_" + code);

        String name = path != null && path.lastIndexOf('/') >= 0
                ? path.substring(path.lastIndexOf('/') + 1) : "rafiq-file";
        if (!name.startsWith("rafiq-")) name = "rafiq-" + name;

        MessageDigest md = MessageDigest.getInstance("SHA-256");
        long written = 0;
        Uri item = null;
        OutputStream os;
        File legacy = null;

        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
            cv.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream");
            cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Rafiq");
            item = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (item == null) throw new Exception("no_downloads");
            os = ctx.getContentResolver().openOutputStream(item);
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), "Rafiq");
            if (!dir.exists()) dir.mkdirs();
            legacy = new File(dir, name);
            os = new FileOutputStream(legacy);
        }
        if (os == null) throw new Exception("no_downloads");

        InputStream in = c.getInputStream();
        byte[] buf = new byte[64 * 1024];
        int n;
        try {
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
                md.update(buf, 0, n);
                written += n;
            }
        } finally {
            try { in.close(); } catch (Exception ignored) {}
            try { os.close(); } catch (Exception ignored) {}
            c.disconnect();
        }

        StringBuilder hex = new StringBuilder();
        for (byte b : md.digest()) hex.append(String.format("%02x", b));
        String got = hex.toString();
        boolean ok = expectSha == null || expectSha.length() == 0 || expectSha.equalsIgnoreCase(got);
        if (!ok) {
            try {
                if (item != null) ctx.getContentResolver().delete(item, null, null);
                if (legacy != null) legacy.delete();
            } catch (Exception ignored) {}
            throw new Exception("hash_mismatch");
        }
        if (written == 0) throw new Exception("empty");
        return Build.VERSION.SDK_INT >= 29 ? "Download/Rafiq/" + name : legacy.getAbsolutePath();
    }
}
