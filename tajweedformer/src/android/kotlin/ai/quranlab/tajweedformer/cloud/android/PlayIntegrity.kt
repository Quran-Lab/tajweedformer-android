package ai.quranlab.tajweedformer.cloud.android

import ai.quranlab.tajweedformer.cloud.IntegrityFailure
import ai.quranlab.tajweedformer.cloud.IntegrityProvider
import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.StandardIntegrityException
import com.google.android.play.core.integrity.StandardIntegrityManager
import com.google.android.play.core.integrity.model.StandardIntegrityErrorCode
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Play Integrity's STANDARD request for the attested token (PLATFORM_CLIENT.md section 2, SPEC 15.4): the provider is
 * prepared once per Cloud project number, then each token request carries `requestHash` = base64url SHA-256 of the
 * server's challenge. The project number comes from Quran Lab's signed config (`flags.play_integrity_project_number`):
 * without it the SDK never calls this. The AAR depends on `com.google.android.play:integrity` since 3.1.0. Where Play
 * services are missing or Play cannot answer, a call throws and the SDK continues with an unattested token.
 *
 * SDK 4.0.5: a failure is an [IntegrityFailure] naming Play's error code
 * (`StandardIntegrityErrorCode`), so the attestation can tell a failure for the moment (`NETWORK_ERROR`, ...) from Play
 * not being on the device (`API_NOT_AVAILABLE`, ...) and from a refusal; no answer within 60 s is `timedOut`. A provider
 * that expired (`INTEGRITY_TOKEN_PROVIDER_INVALID`) is prepared again once.
 */
internal class PlayIntegrity private constructor(private val context: Context) : IntegrityProvider {
    @Volatile private var prepared: Pair<Long, StandardIntegrityManager.StandardIntegrityTokenProvider>? = null

    private fun provider(project: Long): StandardIntegrityManager.StandardIntegrityTokenProvider {
        prepared?.let { (n, p) -> if (n == project) return p }
        val m = IntegrityManagerFactory.createStandard(context.applicationContext)
        val p = await(m.prepareIntegrityToken(
            StandardIntegrityManager.PrepareIntegrityTokenRequest.builder().setCloudProjectNumber(project).build()))
        prepared = project to p
        return p
    }

    override fun token(requestHash: String, cloudProjectNumber: Long): String {
        val request = StandardIntegrityManager.StandardIntegrityTokenRequest.builder().setRequestHash(requestHash).build()
        val t = try {
            await(provider(cloudProjectNumber).request(request))
        } catch (e: IntegrityFailure) {
            // the prepared provider expired: prepare it again, once
            if (e.code != "INTEGRITY_TOKEN_PROVIDER_INVALID") throw e
            prepared = null
            await(provider(cloudProjectNumber).request(request))
        }
        return t.token()
    }

    companion object {
        /** The provider, or null when Play Integrity's classes are not in the app (an app that excluded the dependency). */
        @JvmStatic
        fun create(context: Context): IntegrityProvider? = try {
            Class.forName("com.google.android.play.core.integrity.IntegrityManagerFactory")
            Class.forName("com.google.android.gms.tasks.Tasks")
            PlayIntegrity(context)
        } catch (_: Throwable) {
            null
        }

        /** A Play task's result within 60 s, or its failure as an [IntegrityFailure]. */
        private fun <T> await(task: com.google.android.gms.tasks.Task<T>): T = try {
            Tasks.await(task, 60, TimeUnit.SECONDS)
        } catch (e: TimeoutException) {
            throw IntegrityFailure(null, timedOut = true, cause = e)
        } catch (e: ExecutionException) {
            throw failure(e.cause ?: e)
        } catch (e: Exception) {
            throw failure(e)
        }

        private fun failure(e: Throwable): IntegrityFailure =
            if (e is IntegrityFailure) e else IntegrityFailure((e as? StandardIntegrityException)?.errorCode?.let { name(it) }, cause = e)

        /** Play's error code by its name in `StandardIntegrityErrorCode` (the library's constants), else `play_<n>`. */
        @JvmStatic
        fun name(code: Int): String = when (code) {
            StandardIntegrityErrorCode.API_NOT_AVAILABLE -> "API_NOT_AVAILABLE"
            StandardIntegrityErrorCode.PLAY_STORE_NOT_FOUND -> "PLAY_STORE_NOT_FOUND"
            StandardIntegrityErrorCode.NETWORK_ERROR -> "NETWORK_ERROR"
            StandardIntegrityErrorCode.APP_NOT_INSTALLED -> "APP_NOT_INSTALLED"
            StandardIntegrityErrorCode.PLAY_SERVICES_NOT_FOUND -> "PLAY_SERVICES_NOT_FOUND"
            StandardIntegrityErrorCode.APP_UID_MISMATCH -> "APP_UID_MISMATCH"
            StandardIntegrityErrorCode.TOO_MANY_REQUESTS -> "TOO_MANY_REQUESTS"
            StandardIntegrityErrorCode.CANNOT_BIND_TO_SERVICE -> "CANNOT_BIND_TO_SERVICE"
            StandardIntegrityErrorCode.GOOGLE_SERVER_UNAVAILABLE -> "GOOGLE_SERVER_UNAVAILABLE"
            StandardIntegrityErrorCode.PLAY_STORE_VERSION_OUTDATED -> "PLAY_STORE_VERSION_OUTDATED"
            StandardIntegrityErrorCode.PLAY_SERVICES_VERSION_OUTDATED -> "PLAY_SERVICES_VERSION_OUTDATED"
            StandardIntegrityErrorCode.CLOUD_PROJECT_NUMBER_IS_INVALID -> "CLOUD_PROJECT_NUMBER_IS_INVALID"
            StandardIntegrityErrorCode.REQUEST_HASH_TOO_LONG -> "REQUEST_HASH_TOO_LONG"
            StandardIntegrityErrorCode.CLIENT_TRANSIENT_ERROR -> "CLIENT_TRANSIENT_ERROR"
            StandardIntegrityErrorCode.INTEGRITY_TOKEN_PROVIDER_INVALID -> "INTEGRITY_TOKEN_PROVIDER_INVALID"
            StandardIntegrityErrorCode.INTERNAL_ERROR -> "INTERNAL_ERROR"
            else -> "play_$code"
        }
    }
}
