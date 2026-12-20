package app.rafiqa.mobile;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

/**
 * الرفع بيحصل هنا، مش في الصفحة ومش في ثريد عادي. أندرويد بيقفل التطبيق في الخلفية
 * لو مفيش حاجة ماسكة فيه، فالشغل لازم يبقى في WorkManager: بيتسجّل في قاعدة بياناته،
 * بيكمّل بعد ما النظام يقتل التطبيق، وبيرجع بعد ما الموبايل يتقفل ويشتغل.
 */
public class GalleryWorker extends Worker {

    public GalleryWorker(@NonNull Context ctx, @NonNull WorkerParameters params) {
        super(ctx, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        GalleryUploader up = GalleryUploader.get(getApplicationContext());
        try {
            setForegroundAsync(up.foregroundInfo());
        } catch (Exception ignored) {
            // لو النظام رفض الإشعار، الشغل بيكمل على أي حال.
        }
        try {
            for (int round = 0; round < 200; round++) {
                if (isStopped()) break;
                int r = up.runOnce();
                if (r == GalleryUploader.ROUND_DONE) return Result.success();
                if (r == GalleryUploader.ROUND_RETRY) {
                    // Nothing went up and it was not because there is nothing left:
                    // either the bot has saving stopped, or the network or the server
                    // failed. Come back for the same photos later instead of
                    // finishing the work and going quiet until the app is opened.
                    return Result.retry();
                }
            }
            return Result.retry();
        } catch (Exception e) {
            return Result.retry();
        } finally {
            up.clearNote();
        }
    }
}
