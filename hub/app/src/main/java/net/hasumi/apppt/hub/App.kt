package net.hasumi.apppt.hub

import android.app.Application
import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import net.hasumi.apppt.settings.HubContract
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        SyncScheduler.schedulePeriodic(this)
    }
}

/** プロセスで1つの [HubCore]。ContentProvider は Application より先に作られるので、必要になったときに作る。 */
object Hub {
    @Volatile private var core: HubCore? = null

    fun get(context: Context): HubCore = core ?: synchronized(this) {
        core ?: create(context.applicationContext).also { core = it }
    }

    private fun create(app: Context) = HubCore(
        store = StateStore(File(app.filesDir, "hub.json")),
        api = HubApi(),
        cipher = KeystoreCipher(),
        installed = { installedVersions(app) },
        notifyApp = { app.contentResolver.notifyChange(HubContract.changesUri(it), null) },
    )

    internal fun replaceForTest(replacement: HubCore?) {
        core = replacement
    }

    /** 自分と同じ鍵で署名されたアプリの versionCode。 */
    private fun installedVersions(context: Context): Map<String, Long> {
        val pm = context.packageManager
        return pm.getInstalledPackages(0)
            .filter { pm.checkSignatures(context.packageName, it.packageName) == android.content.pm.PackageManager.SIGNATURE_MATCH }
            .associate { it.packageName to it.version() }
    }

    @Suppress("DEPRECATION")
    private fun PackageInfo.version(): Long =
        if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()
}

/** Android Keystore の鍵（端末の外に出せない）による AES-GCM。 */
class KeystoreCipher : TokenCipher {
    override fun encrypt(plain: String): String {
        val c = Cipher.getInstance(TRANSFORMATION)
        c.init(Cipher.ENCRYPT_MODE, key())
        return Base64.encodeToString(byteArrayOf(c.iv.size.toByte()) + c.iv + c.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }

    override fun decrypt(encrypted: String): String? = try {
        val b = Base64.decode(encrypted, Base64.NO_WRAP)
        val ivEnd = 1 + b[0]
        val c = Cipher.getInstance(TRANSFORMATION)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 1, b[0].toInt()))
        c.doFinal(b, ivEnd, b.size - ivEnd).toString(Charsets.UTF_8)
    } catch (e: GeneralSecurityException) {
        Log.w("AppptHub", "cannot decrypt the device token: $e")
        null
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "device-token"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

object SyncScheduler {
    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun schedulePeriodic(context: Context) {
        val work = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).setConstraints(online).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork("sync", ExistingPeriodicWorkPolicy.KEEP, work)
    }

    /** アプリの変更を、続く変更とまとめて数秒後に送る。オフラインなら、つながったときに送る。 */
    fun requestSoon(context: Context) {
        val work = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(online)
            .setInitialDelay(3, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("sync-soon", ExistingWorkPolicy.REPLACE, work)
    }
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = when (Hub.get(applicationContext).sync()) {
        SyncOutcome.FAILED -> Result.retry()
        else -> Result.success()
    }
}
