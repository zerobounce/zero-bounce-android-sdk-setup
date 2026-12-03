package com.zerobounce.android

import android.content.Context
import android.content.pm.PackageManager
import com.google.gson.FieldNamingPolicy
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.zerobounce.android.ZeroBounceSDK.apiKey
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit


/**
 * The ZeroBounce main class. All the requests are implemented here.
 *
 * It does not implement [ZeroBounceApi]. To mock the SDK in tests, take a [ZeroBounceApi] where
 * your code makes the calls and pass a [ZeroBounceClient] in production: it offers the same
 * request methods for one API key.
 */
object ZeroBounceSDK {

    private val sharedState = SdkState()
    private val threadState = ThreadLocal<SdkState>()

    private fun state(): SdkState = threadState.get() ?: sharedState

    @JvmSynthetic
    internal fun <T> useState(state: SdkState, block: () -> T): T {
        val previous = threadState.get()
        threadState.set(state)
        try {
            return block()
        } finally {
            if (previous == null) threadState.remove() else threadState.set(previous)
        }
    }

    private var apiKey: String?
        get() = state().apiKey
        set(value) { state().apiKey = value }

    /** Why the key given to [initialize] was refused, or null when it was accepted. */
    private var apiKeyProblem: String?
        get() = state().apiKeyProblem
        set(value) { state().apiKeyProblem = value }

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var client: OkHttpClient
        get() = state().client
        set(value) { state().client = value }

    /**
     * Test hook. When set, [initialize] installs it on the OkHttp client so unit tests can
     * answer requests without the network. Production leaves this null.
     */
    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var transportInterceptor: Interceptor?
        get() = state().transportInterceptor
        set(value) { state().transportInterceptor = value }

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var apiBaseUrl: String
        get() = state().apiBaseUrl
        set(value) { state().apiBaseUrl = value }

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var bulkApiBaseUrl: String
        get() = state().bulkApiBaseUrl
        set(value) { state().bulkApiBaseUrl = value }

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var listEvaluatorBaseUrl: String
        get() = state().listEvaluatorBaseUrl
        set(value) { state().listEvaluatorBaseUrl = value }

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var inboxPlacementBaseUrl: String
        get() = state().inboxPlacementBaseUrl
        set(value) { state().inboxPlacementBaseUrl = value }

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var bulkApiScoringBaseUrl: String
        get() = state().bulkApiScoringBaseUrl
        set(value) { state().bulkApiScoringBaseUrl = value }

    @get:JvmSynthetic
    @set:JvmSynthetic
    internal var bulkApiRootUrl: String
        get() = state().bulkApiRootUrl
        set(value) { state().bulkApiRootUrl = value }

    private val priority3Api = Priority3Api()

    // The documented limits of the Inbox Placement Tester.
    private const val MAX_INBOX_PLACEMENT_NAME = 64
    private val INBOX_PLACEMENT_TEST_TYPES = setOf(1, 2, 3)
    private const val MIN_IPT_PAGE_SIZE = 1
    private const val MAX_IPT_PAGE_SIZE = 100

    private val gson = GsonBuilder()
        .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
        .registerTypeAdapter(Date::class.java, GsonDateDeserializer())
        .registerTypeAdapter(Boolean::class.javaObjectType, StrictBooleanAdapter)
        .registerTypeAdapter(Boolean::class.java, StrictBooleanAdapter)
        // Field types are part of the shape (E7): no string field takes a
        // boolean, number, array or object, and no enum a non-string.
        .registerTypeAdapter(String::class.java, StrictTypes.STRING)
        .registerTypeAdapterFactory(StrictTypes.ENUMS_AND_MAPS)
        .create()

    /**
     * Decodes a typed result; a JSON `null` is not one (it is the wrong shape for
     * the call), and getCredits and validate need their fields (E7).
     */
    private inline fun <reified T : JSONConvertable> String.toObject(): T =
        (gson.fromJson(this, T::class.java) ?: throw WrongShapeException())
            .also { StrictTypes.requireFields(T::class.java, this) }

    /**
     * Initializes the SDK.
     *
     * @param apiKey the API key
     * @param apiBaseUrl the API base URL, such as one of the [ZBConstants]. Trailing
     * slashes are removed, so `https://api-eu.zerobounce.net/v2/` and
     * `https://api-eu.zerobounce.net/v2` both send `validate` to `.../v2/validate`.
     */
    fun initialize(apiKey: String, apiBaseUrl: String? = null) {
        initializeWith(apiKey, apiBaseUrl, allowLoopbackHttp = false)
    }

    /** Test-only seam: like [initialize], but a plain-http loopback base URL (a local test server) is accepted. */
    // @JvmSynthetic: `internal` is public in bytecode; this keeps Java callers from reaching the http seam.
    @JvmSynthetic
    internal fun initializeAllowingLoopback(apiKey: String, apiBaseUrl: String? = null) {
        initializeWith(apiKey, apiBaseUrl, allowLoopbackHttp = true)
    }

    private fun initializeWith(apiKey: String, apiBaseUrl: String?, allowLoopbackHttp: Boolean) {
        // All or nothing: the base URL is checked before anything is stored,
        // so a call that throws leaves the key, the client and the base URL as
        // they were, and a caller that catches the error cannot go on with a
        // new key on the old URL.
        apiBaseUrl?.let {
            require(isAllowedApiBaseUrl(it, allowLoopbackHttp)) { "apiBaseUrl must be an https:// URL" }
        }
        val builder = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
        transportInterceptor?.let { builder.addInterceptor(it) }
        client = builder.build()
        // A key with surrounding whitespace or control characters (one read
        // from a file with its newline, say) is not stored, so it is never sent
        // or quoted, unredacted, in a transport error; every call reports why,
        // as ZeroBounceWarmup does. An empty key is still "not initialized".
        if (apiKey.isNotBlank() && hasUnsafeKeyCharacters(apiKey)) {
            this.apiKey = null
            apiKeyProblem = API_KEY_CHARACTERS_PROBLEM
        } else {
            this.apiKey = apiKey
            apiKeyProblem = null
        }
        apiBaseUrl?.let { this.apiBaseUrl = it.trimEnd('/') }
    }

    @JvmSynthetic
    internal fun isAllowedApiBaseUrl(url: String, allowLoopbackHttp: Boolean = false): Boolean {
        val afterScheme = url.substringAfter("://", missingDelimiterValue = "")
        if (afterScheme.isEmpty()) return false
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        if ('@' in authority) return false
        val parsed = url.toHttpUrlOrNull() ?: return false
        if (parsed.host.isEmpty()) return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        if (parsed.isHttps) return true
        if (!allowLoopbackHttp) return false
        return parsed.host == "localhost" || parsed.host == "127.0.0.1" || parsed.host == "::1"
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun urlWithQuery(base: String, params: List<Pair<String, String>>): String {
        if (params.isEmpty()) return base
        val query = params.joinToString("&") { (name, value) -> "${enc(name)}=${enc(value)}" }
        return "$base?$query"
    }

    /**
     * Hands a JSON response to the caller. Only [parse] runs inside the try: a
     * body the SDK cannot decode reaches [errorCallback], while an exception
     * thrown by the caller's own callback, called from [deliver], propagates
     * instead of being reported as if the request had failed.
     */
    private inline fun <R> acceptJson(
        statusCode: Int,
        contentType: String?,
        body: String?,
        errorCallback: (ErrorResponse?) -> Unit,
        parse: (String) -> R,
        messageOnlyIsFailure: Boolean = true,
        deliver: (R) -> Unit,
    ) {
        // A 2xx whose content type is text/html is a proxy's or Cloudflare's
        // page, not an API response, whatever its body looks like.
        if (statusCode <= 299 && isHtmlContentType(contentType)) {
            errorCallback(htmlPageError(statusCode, body.orEmpty()))
            return
        }
        if (!jsonIsUsable(statusCode, body)) {
            errorCallback(httpError(statusCode, body))
            return
        }
        // A 2xx that is nothing but a message ({"message": ...}, {"detail": ...}, {}) is an
        // error on every typed call; validate's greylist answer and the raw-JSON calls
        // (the filters, whose documented success is a message) are exempt.
        if (messageOnlyIsFailure && statusCode <= 299) {
            messageOnlyError(statusCode, body!!)?.let {
                errorCallback(it)
                return
            }
        }
        val parsed = try {
            parse(body!!.trim())
        } catch (e: Exception) {
            errorCallback(parseFailure(statusCode, body, e))
            return
        }
        deliver(parsed)
    }

    /** A raw-JSON call's body; a JSON `null` is not a result. */
    private fun parseJsonValue(body: String): JsonElement =
        JsonParser.parseString(body).also { if (it.isJsonNull) throw WrongShapeException() }

    private fun accountLevelBatchError(response: ZBValidateBatchResponse?): String? {
        val entry = response?.errors?.firstOrNull { it["email_address"]?.toString() == "all" }
            ?: return null
        return entry["error"]?.toString() ?: "Invalid API Key or your account ran out of credits"
    }

    @JvmSynthetic
    internal fun safeFileName(raw: String?): String? =
        raw?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.takeIf { it.isNotBlank() && it != "." && it != ".." }

    @JvmSynthetic
    internal fun downloadSavedName(fileId: String, contentDisposition: String?): String {
        val id = safeFileName(fileId) ?: "download"
        val bare = safeFileName(contentDispositionFileName(contentDisposition))
        return if (bare != null) "${id}_$bare" else "$id.csv"
    }

    /**
     * The file name in a Content-Disposition header: `filename*=UTF-8''...`
     * (percent-decoded) wins over `filename=`, whose quotes are removed.
     * Null when the header names none.
     */
    @JvmSynthetic
    internal fun contentDispositionFileName(header: String?): String? {
        if (header == null) return null
        val params = Regex("""(filename\*?)\s*=\s*("(?:[^"\\]|\\.)*"|[^;]*)""", RegexOption.IGNORE_CASE)
            .findAll(header).toList()
        fun unquote(v: String): String {
            val t = v.trim()
            return if (t.length >= 2 && t.startsWith('"') && t.endsWith('"')) {
                t.substring(1, t.length - 1).replace("\\\"", "\"")
            } else {
                t
            }
        }
        params.firstOrNull { it.groupValues[1].equals("filename*", ignoreCase = true) }?.let { m ->
            val v = unquote(m.groupValues[2])
            val rest = v.substringAfter('\'', "").substringAfter('\'', "")
            val charset = v.substringBefore('\'').ifBlank { "UTF-8" }
            val decoded = try {
                java.net.URLDecoder.decode(rest.replace("+", "%2B"), charset)
            } catch (_: Exception) {
                null
            }
            if (!decoded.isNullOrBlank()) return decoded
        }
        return params.firstOrNull { it.groupValues[1].equals("filename", ignoreCase = true) }
            ?.let { unquote(it.groupValues[2]) }
    }

    /**
     * Validates the given [email].
     *
     * @param email the email address you want to validate
     * @param ipAddress the IP Address the email signed up from (Can be blank)
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     */
    fun validate(
        email: String,
        ipAddress: String?,
        responseCallback: (response: ZBValidateResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        validate(email, ipAddress, null, responseCallback, errorCallback)
    }

    /**
     * Validates the given [email] with optional v2 query parameters.
     */
    fun validate(
        email: String,
        ipAddress: String?,
        options: ZBValidateOptions?,
        responseCallback: (response: ZBValidateResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        if (invalidApiKey(errorCallback)) return
        if (blankParameter(email, "email", errorCallback)) return
        if (options != null && !checkValidateTimeout(options.timeout, errorCallback)) return
        if (!checkCallbackUrl(options, errorCallback)) return

        // Sent only when there is one: an empty ip_address= is not "no address".
        val ipAddressPart = ipAddress?.takeIf { it.isNotBlank() }
        if (options?.usePost == true) {
            val key = apiKey ?: return
            val fields = mutableMapOf(
                "api_key" to key,
                "email" to email,
            )
            ipAddressPart?.let { fields["ip_address"] = it }
            options.timeout?.let { fields["timeout"] = it.toString() }
            options.activityData?.let { fields["activity_data"] = if (it) "true" else "false" }
            options.verifyPlus?.let { fields["verify_plus"] = if (it) "true" else "false" }
            options.domainInfo?.let { fields["domain_info"] = if (it) "true" else "false" }
            options.awaitDomainInfo?.let { fields["await"] = if (it) "true" else "false" }
            options.greylistProcessing?.let { fields["greylist_processing"] = if (it) "true" else "false" }
            options.callbackUrl?.let { fields["callback_url"] = it }
            requestFormPost(
                url = "$apiBaseUrl/validate",
                formFields = fields,
                responseCallback = responseCallback,
                errorCallback = errorCallback,
                messageOnlyIsFailure = false,
            )
            return
        }
        val params = mutableListOf(
            "api_key" to (apiKey ?: ""),
            "email" to email,
        )
        ipAddressPart?.let { params += "ip_address" to it }
        if (options != null) {
            options.timeout?.let { params += "timeout" to it.toString() }
            options.activityData?.let { params += "activity_data" to if (it) "true" else "false" }
            options.verifyPlus?.let { params += "verify_plus" to if (it) "true" else "false" }
            options.domainInfo?.let { params += "domain_info" to if (it) "true" else "false" }
            options.awaitDomainInfo?.let { params += "await" to if (it) "true" else "false" }
            options.greylistProcessing?.let { params += "greylist_processing" to if (it) "true" else "false" }
            options.callbackUrl?.let { params += "callback_url" to it }
        }
        request(
            url = urlWithQuery("$apiBaseUrl/validate", params),
            body = null,
            responseCallback = responseCallback,
            errorCallback = errorCallback,
            // validate's greylist answer {"Message": "..."} is a result.
            messageOnlyIsFailure = false,
        )
    }

    /**
     * Validates a batch of emails.
     *
     * @param emails the email addresses you want to validate
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     */
    fun validateBatch(
        emails: List<ZBValidateBatchData>,
        responseCallback: (response: ZBValidateBatchResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        validateBatch(emails, null, responseCallback, errorCallback)
    }

    /**
     * Validates a batch of emails with optional v2 body parameters.
     *
     * Only [ZBValidateOptions.timeout] (10-120 seconds), [ZBValidateOptions.activityData]
     * and [ZBValidateOptions.verifyPlus] are sent. `domainInfo`, `awaitDomainInfo`,
     * `greylistProcessing`, `callbackUrl` and `usePost` are ignored: the batch is always a JSON POST.
     */
    fun validateBatch(
        emails: List<ZBValidateBatchData>,
        options: ZBValidateOptions?,
        responseCallback: (response: ZBValidateBatchResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        if (invalidApiKey(errorCallback)) return
        val apiKey = apiKey ?: return
        if (options != null && !checkValidateBatchTimeout(options.timeout, errorCallback)) return

        val body = mutableMapOf<String, Any>(
            "api_key" to apiKey,
            "email_batch" to emails
        )
        // LIVE: validatebatch takes timeout as a JSON *string*. Sent as a
        // number the API rejects the whole batch with the account-level
        // "Invalid API Key or your account ran out of credits".
        options?.timeout?.let { body["timeout"] = it.toString() }
        options?.activityData?.let { body["activity_data"] = it }
        options?.verifyPlus?.let { body["verify_plus"] = it }

        requestWithStatus<ZBValidateBatchResponse>(
            url = "$apiBaseUrl/validatebatch",
            body = body,
            responseCallback = { parsed, statusCode ->
                val accountMessage = accountLevelBatchError(parsed)
                if (accountMessage != null) {
                    // The message comes from the body, so it can quote the key.
                    errorCallback(
                        ErrorResponse(errors = arrayListOf(accountMessage), statusCode = statusCode)
                            .redacted(listOf(apiKey)),
                    )
                } else {
                    responseCallback(parsed)
                }
            },
            errorCallback = errorCallback
        )
    }

    /**
     * The callback is where the greylist retry posts its result, so it is
     * meaningless — and rejected by the API — without the retry itself.
     * Checked before any request is sent.
     */
    private fun checkCallbackUrl(
        options: ZBValidateOptions?,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ): Boolean {
        val callbackUrl = options?.callbackUrl ?: return true
        if (callbackUrl.isBlank()) {
            errorCallback(ErrorResponse.parseError("Empty parameter: callback_url"))
            return false
        }
        if (options.greylistProcessing != true) {
            errorCallback(
                ErrorResponse.parseError(
                    "Invalid parameter: callback_url requires greylist_processing to be true"
                )
            )
            return false
        }
        return true
    }

    private fun checkValidateTimeout(
        timeout: Int?,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ): Boolean {
        if (timeout == null || timeout in 3..60) return true
        errorCallback(
            ErrorResponse.parseError("Invalid parameter: timeout (must be between 3 and 60 seconds)")
        )
        return false
    }

    private fun checkValidateBatchTimeout(
        timeout: Int?,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ): Boolean {
        if (timeout == null || timeout in 10..120) return true
        errorCallback(
            ErrorResponse.parseError("Invalid parameter: timeout (must be between 10 and 120 seconds)")
        )
        return false
    }

    /**
     * Find the email and other domain formats based on a given [domain] name.
     *
     * @param domain the email domain for which to find the email format
     * @param firstName the first name of the person whose email format is being searched; optional
     * @param middleName the middle name of the person whose email format is being searched;
     * optional
     * @param lastName the last name of the person whose email format is being searched; optional
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     */
    @Deprecated(
        "The 'guessFormat' method has been split into two specific functions. " +
                "If you are finding a person's email, use 'findEmail()'. " +
                "If you are only determining the domain's email pattern, use 'findDomain()'.",
        level = DeprecationLevel.WARNING
    )
    fun guessFormat(
        domain: String,
        firstName: String? = null,
        middleName: String? = null,
        lastName: String? = null,
        responseCallback: (response: ZBEmailFinderResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        if (invalidApiKey(errorCallback)) return

        val params = mutableListOf("api_key" to (apiKey ?: ""), "domain" to domain)
        firstName?.let { params += "first_name" to it }
        middleName?.let { params += "middle_name" to it }
        lastName?.let { params += "last_name" to it }
        val url = urlWithQuery("$apiBaseUrl/guessformat", params)

        request(
            url = url,
            body = null,
            responseCallback = responseCallback,
            errorCallback = errorCallback,
        )
    }

    /**
     * Finds the email based on a given [firstName], [domain] or [companyName].
     *
     * **Note**: At least one of [domain] or [companyName] must be provided.
     *
     * @param firstName the first name of the person whose email format is being searched
     * @param domain the email domain for which to find the email format
     * @param companyName the company name for which to find the email format
     * @param middleName the middle name of the person whose email format is being searched;
     * optional
     * @param lastName the last name of the person whose email format is being searched; optional
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     */
    fun findEmail(
        firstName: String,
        domain: String? = null,
        companyName: String? = null,
        middleName: String? = null,
        lastName: String? = null,
        responseCallback: (response: ZBFindEmailResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        if (invalidApiKey(errorCallback)) return

        // Validate that at least one of companyName or domain is provided.
        if (companyName.isNullOrBlank() && domain.isNullOrBlank()) {
            errorCallback(
                ErrorResponse.parseError("Either companyName or domain must be provided.")
            )
            return
        }

        val params = mutableListOf("api_key" to (apiKey ?: ""), "first_name" to firstName)
        domain?.let { params += "domain" to it }
        companyName?.let { params += "company_name" to it }
        middleName?.let { params += "middle_name" to it }
        lastName?.let { params += "last_name" to it }
        val url = urlWithQuery("$apiBaseUrl/guessformat", params)

        request(
            url = url,
            body = null,
            responseCallback = responseCallback,
            errorCallback = errorCallback,
        )
    }

    /**
     * Find other domain formats based on a given [domain] or [companyName].
     *
     * **Note**: At least one of [domain] or [companyName] must be provided.
     *
     * @param domain the email domain for which to find the email format
     * @param companyName the company name for which to find the email format
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     */
    fun findDomain(
        domain: String? = null,
        companyName: String? = null,
        responseCallback: (response: ZBFindDomainResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        if (invalidApiKey(errorCallback)) return

        // Validate that at least one of companyName or domain is provided.
        if (companyName.isNullOrBlank() && domain.isNullOrBlank()) {
            errorCallback(
                ErrorResponse.parseError("Either companyName or domain must be provided.")
            )
            return
        }

        val params = mutableListOf("api_key" to (apiKey ?: ""))
        domain?.let { params += "domain" to it }
        companyName?.let { params += "company_name" to it }
        val url = urlWithQuery("$apiBaseUrl/guessformat", params)

        request(
            url = url,
            body = null,
            responseCallback = responseCallback,
            errorCallback = errorCallback,
        )
    }

    /**
     * Returns the API usage between the given dates.
     *
     * @param startDate the start date of when you want to view API usage
     * @param endDate the end date of when you want to view API usage
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     */
    fun getApiUsage(
        startDate: Date,
        endDate: Date,
        responseCallback: (response: ZBGetApiUsageResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        if (invalidApiKey(errorCallback)) return

        val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
        val sDate = dateFormat.format(startDate)
        val eDate = dateFormat.format(endDate)

        request(
            url = urlWithQuery(
                "$apiBaseUrl/getapiusage",
                listOf("api_key" to (apiKey ?: ""), "start_date" to sDate, "end_date" to eDate),
            ),
            body = null,
            responseCallback = responseCallback,
            errorCallback = errorCallback
        )
    }

    /**
     * This API will tell you how many credits you have left on your account.
     * It's simple, fast and easy to use.
     *
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     */
    fun getCredits(
        responseCallback: (response: ZBCreditsResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        if (invalidApiKey(errorCallback)) return

        request(
            url = urlWithQuery("$apiBaseUrl/getcredits", listOf("api_key" to (apiKey ?: ""))),
            body = null,
            responseCallback = responseCallback,
            errorCallback = errorCallback
        )
    }


    /**
     * The sendFile API allows user to send a file for bulk email validation.
     *
     * @param context the app context
     * @param file the file to send
     * @param emailAddressColumnIndex the column index of the email address in the file.
     * Index starts from 1.
     * @param firstNameColumnIndex the column index of the first name column
     * @param lastNameColumnIndex the column index of the last name column
     * @param genderColumnIndex the column index of the gender column
     * @param ipAddressColumnIndex the IP Address the email signed up from
     * @param returnUrl the URL that will be used to call back when the validation is completed
     * @param hasHeaderRow if the first row from the submitted file is a header row
     * @param removeDuplicate if you want the system to remove duplicate emails (true or false,
     * default on the server is true)
     * @param allowPhase2 if not null, sent as `allow_phase_2` (validation bulk only). When true,
     * catch-all (phase 2) validation may run after phase 1 if Verify+ is enabled and the file has
     * more than 10 catch-all emails per API rules; default on the server is false.
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     */
    @Throws(ZBException::class)
    fun sendFile(
        context: Context,
        file: File,
        emailAddressColumnIndex: Int,
        firstNameColumnIndex: Int? = null,
        lastNameColumnIndex: Int? = null,
        genderColumnIndex: Int? = null,
        ipAddressColumnIndex: Int? = null,
        returnUrl: String? = null,
        hasHeaderRow: Boolean = false,
        removeDuplicate: Boolean? = null,
        allowPhase2: Boolean? = null,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        sendFileInternal(
            scoring = false,
            file = file,
            emailAddressColumnIndex = emailAddressColumnIndex,
            firstNameColumnIndex = firstNameColumnIndex,
            lastNameColumnIndex = lastNameColumnIndex,
            genderColumnIndex = genderColumnIndex,
            ipAddressColumnIndex = ipAddressColumnIndex,
            returnUrl = returnUrl,
            hasHeaderRow = hasHeaderRow,
            removeDuplicate = removeDuplicate,
            allowPhase2 = allowPhase2,
            responseCallback = responseCallback,
            errorCallback = errorCallback,
        )
    }

    /**
     * The sendFile API allows user to send a file from a stream (e.g. in-memory CSV or upload stream).
     * The stream is not closed by the SDK.
     */
    @Throws(ZBException::class)
    fun sendFile(
        inputStream: InputStream,
        fileName: String,
        emailAddressColumnIndex: Int,
        firstNameColumnIndex: Int? = null,
        lastNameColumnIndex: Int? = null,
        genderColumnIndex: Int? = null,
        ipAddressColumnIndex: Int? = null,
        returnUrl: String? = null,
        hasHeaderRow: Boolean = false,
        removeDuplicate: Boolean? = null,
        allowPhase2: Boolean? = null,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        sendFileInternalStream(
            scoring = false,
            inputStream = inputStream,
            fileName = fileName,
            emailAddressColumnIndex = emailAddressColumnIndex,
            firstNameColumnIndex = firstNameColumnIndex,
            lastNameColumnIndex = lastNameColumnIndex,
            genderColumnIndex = genderColumnIndex,
            ipAddressColumnIndex = ipAddressColumnIndex,
            returnUrl = returnUrl,
            hasHeaderRow = hasHeaderRow,
            removeDuplicate = removeDuplicate,
            allowPhase2 = allowPhase2,
            responseCallback = responseCallback,
            errorCallback = errorCallback,
        )
    }

    /**
     * The scoringSendFile API allows user to send a file for bulk email validation.
     *
     * @param context the app context
     * @param file the file to send
     * @param emailAddressColumnIndex the column index of the email address in the file.
     * Index starts from 1.
     * @param returnUrl the URL that will be used to call back when the validation is completed
     * @param hasHeaderRow if the first row from the submitted file is a header row
     * @param removeDuplicate if you want the system to remove duplicate emails (true or false,
     * default is true)
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     */
    @Throws(ZBException::class)
    fun scoringSendFile(
        context: Context,
        file: File,
        emailAddressColumnIndex: Int,
        returnUrl: String? = null,
        hasHeaderRow: Boolean = false,
        removeDuplicate: Boolean? = null,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        sendFileInternal(
            scoring = true,
            file = file,
            emailAddressColumnIndex = emailAddressColumnIndex,
            returnUrl = returnUrl,
            hasHeaderRow = hasHeaderRow,
            removeDuplicate = removeDuplicate,
            responseCallback = responseCallback, errorCallback = errorCallback,
        )
    }

    /**
     * The scoringSendFile API allows user to send a file from a stream.
     * The stream is not closed by the SDK.
     */
    @Throws(ZBException::class)
    fun scoringSendFile(
        inputStream: InputStream,
        fileName: String,
        emailAddressColumnIndex: Int,
        returnUrl: String? = null,
        hasHeaderRow: Boolean = false,
        removeDuplicate: Boolean? = null,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        sendFileInternalStream(
            scoring = true,
            inputStream = inputStream,
            fileName = fileName,
            emailAddressColumnIndex = emailAddressColumnIndex,
            returnUrl = returnUrl,
            hasHeaderRow = hasHeaderRow,
            removeDuplicate = removeDuplicate,
            responseCallback = responseCallback,
            errorCallback = errorCallback,
        )
    }

    /**
     * The sendFile API allows user to send a file for bulk email validation. This method
     * implements the actual request logic.
     *
     * @param context the app context
     * @param scoring *true* if the AI scoring should be used, or *false* otherwise
     * @param file the file to send
     * @param emailAddressColumnIndex the column index of the email address in the file.
     * Index starts from 1.
     * @param returnUrl the URL that will be used to call back when the validation is completed
     * @param firstNameColumnIndex the column index of the first name column
     * @param lastNameColumnIndex the column index of the last name column
     * @param genderColumnIndex the column index of the gender column
     * @param ipAddressColumnIndex the IP Address the email signed up from
     * @param hasHeaderRow if the first row from the submitted file is a header row
     * @param removeDuplicate if you want the system to remove duplicate emails (true or false,
     * default on the server is true)
     * @param allowPhase2 validation bulk only; multipart `allow_phase_2` when non-null
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     */
    @Throws(ZBException::class)
    private fun sendFileInternal(
        scoring: Boolean,
        file: File,
        emailAddressColumnIndex: Int,
        returnUrl: String? = null,
        firstNameColumnIndex: Int? = null,
        lastNameColumnIndex: Int? = null,
        genderColumnIndex: Int? = null,
        ipAddressColumnIndex: Int? = null,
        hasHeaderRow: Boolean = false,
        removeDuplicate: Boolean? = null,
        allowPhase2: Boolean? = null,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return

        // No storage-permission gate: on Android 13+ READ_EXTERNAL_STORAGE cannot be
        // granted and WRITE_EXTERNAL_STORAGE does nothing since API 30. A file that
        // cannot be read is reported here, before any request is sent.
        if (!file.exists()) {
            val errorResponse = ErrorResponse.parseError("File does not exist")
            errorCallback(errorResponse)
            return
        }
        if (!file.isFile || !file.canRead()) {
            errorCallback(ErrorResponse.parseError("File cannot be read"))
            return
        }

        if (emailAddressColumnIndex < 1) {
            // Reported like every other bad argument, before any request is sent.
            errorCallback(ErrorResponse.parseError("Index for emailAddressColumnIndex must start from 1."))
            return
        }

        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                file.name,
                file.asRequestBody("application/octet-stream".toMediaTypeOrNull())
            )
            .addFormDataPart("api_key", "$apiKey")
            .addFormDataPart("email_address_column", "$emailAddressColumnIndex")

        if (returnUrl != null) {
            builder.addFormDataPart("return_url", "$returnUrl")
        }
        if (firstNameColumnIndex != null) {
            builder.addFormDataPart("first_name_column", "$firstNameColumnIndex")
        }
        if (lastNameColumnIndex != null) {
            builder.addFormDataPart("last_name_column", "$lastNameColumnIndex")
        }
        if (genderColumnIndex != null) {
            builder.addFormDataPart("gender_column", "$genderColumnIndex")
        }
        if (ipAddressColumnIndex != null) {
            builder.addFormDataPart("ip_address_column", "$ipAddressColumnIndex")
        }

        builder.addFormDataPart("has_header_row", "$hasHeaderRow")

        if (removeDuplicate != null) {
            builder.addFormDataPart("remove_duplicate", "$removeDuplicate")
        }
        if (!scoring && allowPhase2 != null) {
            builder.addFormDataPart("allow_phase_2", "$allowPhase2")
        }

        val baseUrl = if (scoring) bulkApiScoringBaseUrl else bulkApiBaseUrl
        val requestBuilder = Request.Builder()
            .url("$baseUrl/sendfile")
            .post(builder.build())

        val request = requestBuilder.build()

        val call = client.newCall(request)
        call.enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                val onError = redacting(call) { errorCallback(it) }
                val json = readBody(call, response) { onError(it) } ?: return

                acceptJson(response.code, response.header("Content-Type"), json, onError, { it.toObject<ZBSendFileResponse>() }) {
                    responseCallback(it)
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                errorCallback(transportError(call, e))
            }
        })

    }

    @Throws(ZBException::class)
    /**
     * Reads a caller's upload stream. A stream that fails is reported to
     * [errorCallback] (status 0, no request sent) rather than thrown at the caller.
     */
    @JvmSynthetic
    internal fun readUploadStream(
        inputStream: InputStream,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ): okhttp3.RequestBody? {
        val bytes = try {
            inputStream.readBytes()
        } catch (e: Exception) {
            errorCallback(ErrorResponse.parseError("Could not read the upload stream (${e.message ?: "I/O error"})."))
            return null
        }
        return bytes.toRequestBody("text/csv".toMediaTypeOrNull())
    }

    private fun sendFileInternalStream(
        scoring: Boolean,
        inputStream: InputStream,
        fileName: String,
        emailAddressColumnIndex: Int,
        returnUrl: String? = null,
        firstNameColumnIndex: Int? = null,
        lastNameColumnIndex: Int? = null,
        genderColumnIndex: Int? = null,
        ipAddressColumnIndex: Int? = null,
        hasHeaderRow: Boolean = false,
        removeDuplicate: Boolean? = null,
        allowPhase2: Boolean? = null,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        if (emailAddressColumnIndex < 1) {
            // Reported like every other bad argument, before any request is sent.
            errorCallback(ErrorResponse.parseError("Index for emailAddressColumnIndex must start from 1."))
            return
        }

        val fileBody = readUploadStream(inputStream, errorCallback) ?: return
        val builder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", fileName, fileBody)
            .addFormDataPart("api_key", "$apiKey")
            .addFormDataPart("email_address_column", "$emailAddressColumnIndex")

        if (returnUrl != null) builder.addFormDataPart("return_url", returnUrl)
        if (firstNameColumnIndex != null) builder.addFormDataPart("first_name_column", "$firstNameColumnIndex")
        if (lastNameColumnIndex != null) builder.addFormDataPart("last_name_column", "$lastNameColumnIndex")
        if (genderColumnIndex != null) builder.addFormDataPart("gender_column", "$genderColumnIndex")
        if (ipAddressColumnIndex != null) builder.addFormDataPart("ip_address_column", "$ipAddressColumnIndex")
        builder.addFormDataPart("has_header_row", "$hasHeaderRow")
        if (removeDuplicate != null) builder.addFormDataPart("remove_duplicate", "$removeDuplicate")
        if (!scoring && allowPhase2 != null) {
            builder.addFormDataPart("allow_phase_2", "$allowPhase2")
        }

        val baseUrl = if (scoring) bulkApiScoringBaseUrl else bulkApiBaseUrl
        val request = Request.Builder()
            .url("$baseUrl/sendfile")
            .post(builder.build())
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                val onError = redacting(call) { errorCallback(it) }
                val json = readBody(call, response) { onError(it) } ?: return
                acceptJson(response.code, response.header("Content-Type"), json, onError, { it.toObject<ZBSendFileResponse>() }) {
                    responseCallback(it)
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                errorCallback(transportError(call, e))
            }
        })
    }

    /**
     * Returns the status of a file submitted for email validation.
     *
     * @param fileId the returned file ID when calling sendFile API
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     */
    fun fileStatus(
        fileId: String,
        responseCallback: (response: ZBFileStatusResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        fileStatusInternal(
            scoring = false,
            fileId = fileId,
            responseCallback = responseCallback,
            errorCallback = errorCallback
        )
    }

    /**
     * Returns the status of a file submitted for email validation using the AI Scoring request.
     *
     * @param fileId the returned file ID when calling scoringSendFile API
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     */
    fun scoringFileStatus(
        fileId: String,
        responseCallback: (response: ZBFileStatusResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        fileStatusInternal(
            scoring = true,
            fileId = fileId,
            responseCallback = responseCallback,
            errorCallback = errorCallback
        )
    }

    /**
     * Returns the status of a file submitted for email validation. This method implements the
     * actual request logic.
     *
     * @param scoring *true* if the AI scoring should be used, or *false* otherwise
     * @param fileId the returned file ID when calling either the sendFile or scoringSendFile
     * APIs
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     */
    private fun fileStatusInternal(
        scoring: Boolean,
        fileId: String,
        responseCallback: (response: ZBFileStatusResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        if (invalidApiKey(errorCallback)) return
        if (blankParameter(fileId, "file_id", errorCallback)) return

        val baseUrl = if (scoring) bulkApiScoringBaseUrl else bulkApiBaseUrl
        request(
            url = urlWithQuery(
                "$baseUrl/filestatus",
                listOf("api_key" to (apiKey ?: ""), "file_id" to fileId),
            ),
            body = null,
            responseCallback = responseCallback,
            errorCallback = errorCallback
        )
    }

    /**
     * The getFile API allows users to get the validation results file for the file been
     * submitted using sendFile API.
     *
     * @param context the app context
     * @param fileId the returned file ID when calling sendFile API
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     * @param downloadType optional `download_type` query value (phase_1, phase_2, combined)
     * @param activityData if not null, sent as `activity_data` (validation bulk only)
     */
    fun getFile(
        context: Context,
        fileId: String,
        responseCallback: (response: ZBGetFileResponse) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
        downloadType: ZBDownloadType? = null,
        activityData: Boolean? = null,
    ) {
        getFileInternal(
            context = context,
            scoring = false,
            fileId = fileId,
            downloadType = downloadType,
            activityData = activityData,
            responseCallback = responseCallback,
            errorCallback = errorCallback
        )
    }

    /**
     * The scoringGetFile API allows users to get the validation results file for the file been
     * submitted using scoringSendFile API.
     *
     * @param context the app context
     * @param fileId the returned file ID when calling scoringSendFile API
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     * @param downloadType optional `download_type` query value (phase_1, phase_2, combined)
     */
    fun scoringGetFile(
        context: Context,
        fileId: String,
        responseCallback: (response: ZBGetFileResponse) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
        downloadType: ZBDownloadType? = null,
    ) {
        getFileInternal(
            context = context,
            scoring = true,
            fileId = fileId,
            downloadType = downloadType,
            activityData = null,
            responseCallback = responseCallback,
            errorCallback = errorCallback
        )
    }

    /**
     * The getFile API allows users to get the validation results file for the file that has
     * been submitted. This method implements the actual request logic.
     *
     * @param context the app context
     * @param scoring *true* if the AI scoring should be used, or *false* otherwise
     * @param fileId the returned file ID when calling either the sendFile or scoringSendFile
     * APIs
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     */
    private fun getFileInternal(
        context: Context,
        scoring: Boolean,
        fileId: String,
        downloadType: ZBDownloadType? = null,
        activityData: Boolean? = null,
        responseCallback: (response: ZBGetFileResponse) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        if (invalidApiKey(errorCallback)) return
        if (blankParameter(fileId, "file_id", errorCallback)) return

        if (context.getExternalFilesDir(null) == null) {
            errorCallback(ErrorResponse.parseError("No external files directory available"))
            return
        }

        val baseUrl = if (scoring) bulkApiScoringBaseUrl else bulkApiBaseUrl
        val params = mutableListOf("api_key" to (apiKey ?: ""), "file_id" to fileId)
        downloadType?.let { params += "download_type" to it.apiValue }
        if (!scoring && activityData != null) {
            params += "activity_data" to activityData.toString()
        }
        val requestBuilder = Request.Builder()
            .url(urlWithQuery("$baseUrl/getfile", params))

        val request = requestBuilder.build()

        val call = client.newCall(request)
        call.enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                val onError = redacting(call) { errorCallback(it) }
                response.use {
                    val dir = context.getExternalFilesDir(null)
                    if (dir == null) {
                        onError(ErrorResponse.parseError("No external files directory available"))
                        return
                    }
                    val file = File(dir, downloadSavedName(fileId, it.headers["content-disposition"]))
                    // Only the download is inside the try, so an exception from
                    // the caller's own callback propagates.
                    val error = try {
                        saveDownload(it, file)
                    } catch (e: IOException) {
                        transportError(call, e)
                    } catch (e: RuntimeException) {
                        transportError(call, IOException(e.message ?: e.javaClass.simpleName))
                    }
                    if (error != null) {
                        onError(error)
                    } else {
                        responseCallback(ZBGetFileResponse(file.path))
                    }
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                errorCallback(transportError(call, e))
            }
        })
    }

    /**
     * Delete a file.
     *
     * @param fileId the returned file ID when calling sendFile API
     * @param successCallback the response callback
     * @param errorCallback the error callback
     */
    fun deleteFile(
        fileId: String,
        successCallback: (response: ZBDeleteFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        deleteFileInternal(
            scoring = false,
            fileId = fileId,
            successCallback = successCallback,
            errorCallback = errorCallback
        )
    }

    /**
     * Delete a file submitted using the scoring API.
     *
     * @param fileId the returned file ID when calling sendFile API
     * @param successCallback the response callback
     * @param errorCallback the error callback
     */
    fun scoringDeleteFile(
        fileId: String,
        successCallback: (response: ZBDeleteFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        deleteFileInternal(
            scoring = true,
            fileId = fileId,
            successCallback = successCallback,
            errorCallback = errorCallback
        )
    }

    /**
     * Delete a file. This method implements the actual request logic.
     *
     * @param fileId the returned file ID when calling sendFile API
     * @param scoring *true* if the AI scoring should be used, or *false* otherwise
     * @param successCallback the response callback
     * @param errorCallback the error callback
     */
    private fun deleteFileInternal(
        scoring: Boolean,
        fileId: String,
        successCallback: (response: ZBDeleteFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        if (invalidApiKey(errorCallback)) return
        if (blankParameter(fileId, "file_id", errorCallback)) return

        val baseUrl = if (scoring) bulkApiScoringBaseUrl else bulkApiBaseUrl
        request(
            url = urlWithQuery(
                "$baseUrl/deletefile",
                listOf("api_key" to (apiKey ?: ""), "file_id" to fileId),
            ),
            body = null,
            responseCallback = successCallback,
            errorCallback = errorCallback
        )
    }

    /**
     * The request returns data regarding opens, clicks, forwards and unsubscribes that have
     * taken place in the past 30, 90, 180 or 365 days.
     *
     * @param email the email address
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     */
    fun getActivityData(
        email: String,
        responseCallback: (response: ZBActivityDataResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        if (invalidApiKey(errorCallback)) return
        if (blankParameter(email, "email", errorCallback)) return

        request(
            url = urlWithQuery(
                "$apiBaseUrl/activity",
                listOf("api_key" to (apiKey ?: ""), "email" to email),
            ),
            body = null,
            responseCallback = responseCallback,
            errorCallback = errorCallback
        )
    }

    // Priority 3 — bulk email finder, domain search, list evaluator, filters, S3

    fun sendEmailFinderFile(
        file: File,
        domainColumn: Int,
        options: ZBEmailFinderSendFileOptions? = null,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.sendEmailFinderFile(file, domainColumn, options, responseCallback, errorCallback)
    }

    fun sendEmailFinderFileStream(
        inputStream: InputStream,
        fileName: String,
        domainColumn: Int,
        options: ZBEmailFinderSendFileOptions? = null,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.sendEmailFinderFileStream(
            inputStream,
            fileName,
            domainColumn,
            options,
            responseCallback,
            errorCallback,
        )
    }

    fun emailFinderFileStatus(
        fileId: String,
        responseCallback: (response: ZBFileStatusResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        if (blankParameter(fileId, "file_id", errorCallback)) return
        priority3Api.bulkRootFileStatus(priority3EmailFinderBaseUrl(), fileId, responseCallback, errorCallback)
    }

    fun emailFinderGetFile(
        fileId: String,
        downloadPath: String,
        responseCallback: (response: ZBGetFileResponse) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        if (blankParameter(fileId, "file_id", errorCallback)) return
        priority3Api.bulkRootGetFile(priority3EmailFinderBaseUrl(), fileId, downloadPath, responseCallback, errorCallback)
    }

    fun emailFinderDeleteFile(
        fileId: String,
        responseCallback: (response: ZBDeleteFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        if (blankParameter(fileId, "file_id", errorCallback)) return
        priority3Api.bulkRootDeleteFile(priority3EmailFinderBaseUrl(), fileId, responseCallback, errorCallback)
    }

    fun sendDomainSearchFile(
        file: File,
        domainColumn: Int,
        options: ZBDomainSearchSendFileOptions? = null,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.sendDomainSearchFile(file, domainColumn, options, responseCallback, errorCallback)
    }

    fun sendDomainSearchFileStream(
        inputStream: InputStream,
        fileName: String,
        domainColumn: Int,
        options: ZBDomainSearchSendFileOptions? = null,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.sendDomainSearchFileStream(
            inputStream,
            fileName,
            domainColumn,
            options,
            responseCallback,
            errorCallback,
        )
    }

    fun domainSearchFileStatus(
        fileId: String,
        responseCallback: (response: ZBFileStatusResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        if (blankParameter(fileId, "file_id", errorCallback)) return
        priority3Api.bulkRootFileStatus(priority3DomainSearchBaseUrl(), fileId, responseCallback, errorCallback)
    }

    fun domainSearchGetFile(
        fileId: String,
        downloadPath: String,
        responseCallback: (response: ZBGetFileResponse) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        if (blankParameter(fileId, "file_id", errorCallback)) return
        priority3Api.bulkRootGetFile(priority3DomainSearchBaseUrl(), fileId, downloadPath, responseCallback, errorCallback)
    }

    fun domainSearchDeleteFile(
        fileId: String,
        responseCallback: (response: ZBDeleteFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        if (blankParameter(fileId, "file_id", errorCallback)) return
        priority3Api.bulkRootDeleteFile(priority3DomainSearchBaseUrl(), fileId, responseCallback, errorCallback)
    }

    fun sendListEvaluatorFile(
        file: File,
        emailAddressColumn: Int,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.sendListEvaluatorFile(file, emailAddressColumn, responseCallback, errorCallback)
    }

    fun sendListEvaluatorFileStream(
        inputStream: InputStream,
        fileName: String,
        emailAddressColumn: Int,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.sendListEvaluatorFileStream(
            inputStream,
            fileName,
            emailAddressColumn,
            responseCallback,
            errorCallback,
        )
    }

    fun getListEvaluatorResult(
        fileId: String,
        responseCallback: (response: JsonElement?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.getListEvaluatorResult(fileId, responseCallback, errorCallback)
    }

    /**
     * Submits a finished evaluation for validation. POST /v2/send-evaluated-file/
     *
     * LIVE: this takes the list evaluator's file_id as a form field, not the
     * file upload the docs describe.
     */
    fun sendEvaluatedFile(
        fileId: String,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.sendEvaluatedFile(fileId, responseCallback, errorCallback)
    }

    fun addFilter(
        rule: String,
        target: String,
        value: String,
        responseCallback: (response: JsonElement?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.addFilter(rule, target, value, responseCallback, errorCallback)
    }

    fun listFilters(
        usePost: Boolean,
        responseCallback: (response: JsonElement?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.listFilters(usePost, responseCallback, errorCallback)
    }

    fun deleteFilter(
        rule: String,
        target: String,
        value: String,
        responseCallback: (response: JsonElement?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.deleteFilter(rule, target, value, responseCallback, errorCallback)
    }

    fun listS3Files(
        bucket: String? = null,
        search: String? = null,
        responseCallback: (response: JsonElement?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.listS3Files(bucket, search, responseCallback, errorCallback)
    }

    /**
     * Validates a file in your Amazon S3 bucket.
     *
     * LIVE: [ZBValidateS3FileOptions.returnUrl] is required. Without it the
     * API answers 400 "Provided return URL is not permitted: None".
     */
    fun validateS3File(
        options: ZBValidateS3FileOptions,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.validateS3File(options, responseCallback, errorCallback)
    }

    /**
     * Scores a file in your Amazon S3 bucket.
     *
     * LIVE: [ZBScoreS3FileOptions.returnUrl] is required, as it is on every
     * other S3 and SFTP job.
     */
    fun scoreS3File(
        options: ZBScoreS3FileOptions,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.scoreS3File(options, responseCallback, errorCallback)
    }

    /**
     * Exports a validated or scored file back to Amazon S3.
     *
     * Pass null for [exportBucket] to use the export bucket from your
     * ZeroBounce settings.
     */
    fun exportS3File(
        fileId: String,
        exportBucket: String?,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.exportS3File(fileId, exportBucket, responseCallback, errorCallback)
    }

    /** Runs the email finder on a file in your Amazon S3 bucket. */
    fun emailFinderS3File(
        options: ZBBulkFileJobOptions,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.emailFinderS3File(options, responseCallback, errorCallback)
    }

    /** Runs domain search on a file in your Amazon S3 bucket. */
    fun domainSearchS3File(
        options: ZBBulkFileJobOptions,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.domainSearchS3File(options, responseCallback, errorCallback)
    }

    /**
     * Validates a file from your SFTP/FTP server.
     *
     * LIVE: the docs list this job's file_name as optional, but the API
     * rejects the call without it, so [ZBBulkFileJobOptions.fileName] is
     * required here too, as is [ZBBulkFileJobOptions.returnUrl].
     */
    fun validateSFTPFile(
        options: ZBBulkFileJobOptions,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.validateSFTPFile(options, responseCallback, errorCallback)
    }

    /** Scores a file from your SFTP/FTP server. */
    fun scoreSFTPFile(
        options: ZBBulkFileJobOptions,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.scoreSFTPFile(options, responseCallback, errorCallback)
    }

    /** Runs the email finder on a file from your SFTP/FTP server. */
    fun emailFinderSFTPFile(
        options: ZBBulkFileJobOptions,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.emailFinderSFTPFile(options, responseCallback, errorCallback)
    }

    /** Runs domain search on a file from your SFTP/FTP server. */
    fun domainSearchSFTPFile(
        options: ZBBulkFileJobOptions,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.domainSearchSFTPFile(options, responseCallback, errorCallback)
    }

    /**
     * Exports a validated or scored file back to your SFTP/FTP server.
     *
     * Note the field name: this endpoint takes export_path, not the
     * export_bucket that [exportS3File] sends. Pass null to use the export
     * path from your ZeroBounce settings.
     */
    fun exportSFTPFile(
        fileId: String,
        exportPath: String?,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.exportSFTPFile(fileId, exportPath, responseCallback, errorCallback)
    }

    // Inbox Placement Tester (bulkapi.zerobounce.net/api/ipt). LIVE: the API
    // key goes in an Authorization: Bearer header, never on the query string.
    // Bodies are camelCase JSON and errors come back under a "detail" key.
    // Spends the account's inbox-test credits.

    /** Seed providers available for new tests. */
    fun getInboxPlacementProviders(
        responseCallback: (response: JsonElement?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.inboxPlacementRequest("GET", "/providers", emptyMap(), null, responseCallback, errorCallback)
    }

    /** Supported test types and the default one. */
    fun getInboxPlacementTestTypes(
        responseCallback: (response: JsonElement?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.inboxPlacementRequest("GET", "/test-types", emptyMap(), null, responseCallback, errorCallback)
    }

    /**
     * Starts a test and returns its seed list.
     *
     * The documented limits are checked before the request: [name] is at most
     * 64 characters, [ZBCreateInboxPlacementTestOptions.testType] is 1, 2 or
     * 3, and type 1 needs a senderEmail. The API spends inbox-test credits on
     * a test it accepts, so a call it would only reject is not worth sending.
     */
    fun createInboxPlacementTest(
        name: String,
        options: ZBCreateInboxPlacementTestOptions?,
        responseCallback: (response: JsonElement?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        if (name.isBlank()) {
            errorCallback(ErrorResponse.parseError("Empty parameter: name"))
            return
        }
        if (name.length > MAX_INBOX_PLACEMENT_NAME) {
            errorCallback(
                ErrorResponse.parseError(
                    "Invalid parameter: name (must be at most $MAX_INBOX_PLACEMENT_NAME characters)",
                ),
            )
            return
        }
        val testType = options?.testType
        if (testType != null && testType !in INBOX_PLACEMENT_TEST_TYPES) {
            errorCallback(ErrorResponse.parseError("Invalid parameter: test_type (must be 1, 2 or 3)"))
            return
        }
        // Type 1 mails the seeds from your own address, so it has to be given.
        if (testType == 1 && options?.senderEmail.isNullOrBlank()) {
            errorCallback(ErrorResponse.parseError("Empty parameter: sender_email"))
            return
        }
        val body = mutableMapOf<String, Any?>("name" to name)
        options?.testType?.let { body["testType"] = it }
        options?.senderEmail?.let { body["senderEmail"] = it }
        options?.providerIds?.let { body["providerIds"] = it }
        options?.seedIds?.let { body["seedIds"] = it }
        options?.providers?.let { body["providers"] = it }
        options?.webhookUrl?.let { body["webhookUrl"] = it }
        priority3Api.inboxPlacementRequest("POST", "/test", emptyMap(), body, responseCallback, errorCallback)
    }

    /** The results of one test. */
    fun getInboxPlacementTest(
        testId: String,
        responseCallback: (response: JsonElement?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        val segment = inboxPlacementTestSegment(testId, errorCallback) ?: return
        priority3Api.inboxPlacementRequest("GET", "/test/$segment", emptyMap(), null, responseCallback, errorCallback)
    }

    /**
     * The account's tests, newest first.
     *
     * [ZBListInboxPlacementTestsOptions.pageSize] must be 1 to 100.
     */
    fun listInboxPlacementTests(
        options: ZBListInboxPlacementTestsOptions?,
        responseCallback: (response: JsonElement?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        val pageSize = options?.pageSize
        if (pageSize != null && pageSize !in MIN_IPT_PAGE_SIZE..MAX_IPT_PAGE_SIZE) {
            errorCallback(
                ErrorResponse.parseError(
                    "Invalid parameter: page_size (must be between $MIN_IPT_PAGE_SIZE and $MAX_IPT_PAGE_SIZE)",
                ),
            )
            return
        }
        val query = mutableMapOf<String, String>()
        options?.status?.let { query["status"] = it }
        options?.createdAfter?.let { query["createdAfter"] = it }
        options?.createdBefore?.let { query["createdBefore"] = it }
        options?.page?.let { query["page"] = it.toString() }
        // LIVE: the page size is page_size. Sent as the documented pageSize it
        // is silently ignored and the whole list comes back unpaginated.
        pageSize?.let { query["page_size"] = it.toString() }
        // LIVE: the listing is GET /tests (plural). /test is the single-test
        // path and answers Method "GET" not allowed.
        priority3Api.inboxPlacementRequest("GET", "/tests", query, null, responseCallback, errorCallback)
    }

    /** Deletes one test. */
    fun deleteInboxPlacementTest(
        testId: String,
        responseCallback: (response: JsonElement?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        val segment = inboxPlacementTestSegment(testId, errorCallback) ?: return
        priority3Api.inboxPlacementRequest("DELETE", "/test/$segment", emptyMap(), null, responseCallback, errorCallback)
    }

    /** The configured webhook. */
    fun getInboxPlacementWebhook(
        responseCallback: (response: JsonElement?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        priority3Api.inboxPlacementRequest("GET", "/webhook", emptyMap(), null, responseCallback, errorCallback)
    }

    /** Sets the webhook that test results post to. */
    fun setInboxPlacementWebhook(
        webhookUrl: String,
        responseCallback: (response: JsonElement?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        if (invalidApiKey(errorCallback)) return
        if (webhookUrl.isBlank()) {
            errorCallback(ErrorResponse.parseError("Empty parameter: webhook_url"))
            return
        }
        priority3Api.inboxPlacementRequest(
            "PUT",
            "/webhook",
            emptyMap(),
            mapOf("webhookUrl" to webhookUrl),
            responseCallback,
            errorCallback,
        )
    }

    private fun inboxPlacementTestSegment(
        testId: String,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ): String? {
        if (testId.isBlank()) {
            errorCallback(ErrorResponse.parseError("Empty parameter: test_id"))
            return null
        }
        return encPathSegment(testId.trim())
    }

    /**
     * Real-time AI scoring for a single email (GET /scoring).
     */
    fun scoreEmail(
        email: String,
        responseCallback: (response: ZBScoreEmailResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        if (invalidApiKey(errorCallback)) return
        if (blankParameter(email, "email", errorCallback)) return

        request(
            url = urlWithQuery(
                "$apiBaseUrl/scoring",
                listOf("api_key" to (apiKey ?: ""), "email" to email),
            ),
            body = null,
            responseCallback = responseCallback,
            errorCallback = errorCallback
        )
    }

    /**
     * Real-time AI scoring for a single email (POST /scoring, form-encoded).
     */
    fun scoreEmailPost(
        email: String,
        responseCallback: (response: ZBScoreEmailResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit
    ) {
        if (invalidApiKey(errorCallback)) return
        if (blankParameter(email, "email", errorCallback)) return
        val key = apiKey ?: return

        requestFormPost(
            url = "$apiBaseUrl/scoring",
            formFields = mapOf("api_key" to key, "email" to email),
            responseCallback = responseCallback,
            errorCallback = errorCallback
        )
    }

    /**
     * Checks if the [apiKey] is invalid or not and if it is, then it throws an error through
     * the provided [errorCallback].
     *
     * @param errorCallback the error callback
     * @return **true** if the [apiKey] is null or **false** otherwise
     */
    private fun invalidApiKey(errorCallback: (ErrorResponse) -> Unit): Boolean {
        apiKeyProblem?.let {
            errorCallback(ErrorResponse.parseError(it))
            return true
        }
        if (apiKey.isNullOrBlank()) {
            val errorResponse = ErrorResponse.parseError(
                "ZeroBounce SDK is not initialized. Please call ZeroBounceSDK.initialize(context, apiKey) first!"
            )
            errorCallback(errorResponse)
            return true
        }
        return false
    }

    /**
     * Rejects a blank or whitespace-only [value] for the parameter [name]
     * through [errorCallback], before any request is sent.
     *
     * @return **true** if the value was rejected
     */
    private fun blankParameter(
        value: String,
        name: String,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ): Boolean {
        if (value.isNotBlank()) return false
        errorCallback(ErrorResponse.parseError("Empty parameter: $name"))
        return true
    }

    private fun redactSecret(value: String): String {
        return value.replace(Regex("(?i)([?&]api_key=)[^&]*"), "$1REDACTED")
    }

    /**
     * The API key a request carries: in its query, its Bearer header (the Inbox
     * Placement Tester), an `api_key` form or multipart field, or a JSON body. Read from the
     * request itself, because a callback runs on OkHttp's thread, outside the
     * [ZeroBounceClient] whose key it was.
     */
    private fun requestKeys(request: Request): List<String> {
        val keys = mutableListOf<String>()
        request.url.queryParameterValues("api_key").filterNotNullTo(keys)
        request.header("Authorization")?.removePrefix("Bearer ")?.let { keys.add(it) }
        when (val body = request.body) {
            is FormBody -> for (i in 0 until body.size) {
                if (body.name(i) == "api_key") keys.add(body.value(i))
            }
            is MultipartBody -> for (part in body.parts) {
                val disposition = part.headers?.get("Content-Disposition").orEmpty()
                if (disposition.contains("name=\"api_key\"")) {
                    val buffer = okio.Buffer()
                    part.body.writeTo(buffer)
                    keys.add(buffer.readUtf8())
                }
            }
            null -> Unit
            else -> if (body.contentType()?.subtype == "json" && body.contentLength() in 0..65_536) {
                // validatebatch sends the key in its JSON body.
                runCatching {
                    val buffer = okio.Buffer()
                    body.writeTo(buffer)
                    val value = JsonParser.parseString(buffer.readUtf8()).asJsonObject.get("api_key")
                    if (value != null && value.isJsonPrimitive) keys.add(value.asString)
                }
            }
        }
        return keys.filter { it.isNotEmpty() }
    }

    /**
     * A transport failure: a refused or dropped connection, a timeout, or a
     * body cut short. It carries status 0, and the key is redacted from the
     * platform's message, which can quote the request URL.
     */
    @JvmSynthetic
    internal fun transportError(call: Call, e: IOException): ErrorResponse {
        val keys = requestKeys(call.request())
        // Every spelling of the key (raw, URL-encoded, JSON-escaped), then the
        // form OkHttp writes it in a query.
        var message = redactSecrets(redactSecret(e.message ?: e.javaClass.simpleName), keys)
        for (key in keys) {
            message = message.replace(encQuery(key), "***", ignoreCase = true)
        }
        return ErrorResponse(errors = arrayListOf(message))
    }

    /**
     * [errorCallback], with the keys [call] carries redacted from every message
     * it is given. An error body can quote the request back, and with it the
     * key: a 400 "Bad request: https://...?api_key=..." or
     * {"error": "Invalid API key ..."}. Every response handler reports through
     * this, so every error built from a body goes through it.
     */
    @JvmSynthetic
    internal fun redacting(call: Call, errorCallback: (ErrorResponse?) -> Unit): (ErrorResponse?) -> Unit {
        val keys = requestKeys(call.request())
        return { error -> errorCallback(error?.redacted(keys)) }
    }

    /**
     * Reads a response body. A body cut short (fewer bytes than its
     * Content-Length, or a connection closed mid-body) throws here, inside
     * OkHttp's onResponse, where OkHttp would only log it and neither callback
     * would run; it goes to [errorCallback] as a transport failure instead.
     *
     * @return the body, or null when the read failed and was reported
     */
    @JvmSynthetic
    internal fun readBody(call: Call, response: Response, errorCallback: (ErrorResponse?) -> Unit): String? =
        try {
            bodyText(response)
        } catch (e: IOException) {
            errorCallback(transportError(call, e))
            null
        }

    /**
     * The helper method that handles any type of request.
     *
     * @param url the url
     * @param body if not null, then this will be the request's body data adn the request is
     * considered a POST request; otherwise, the request is considered a GET request
     * @param responseCallback the response callback
     * @param errorCallback the error callback
     */
    private inline fun <reified T> request(
        url: String,
        body: Map<String, Any>?,
        crossinline responseCallback: (response: T?) -> Unit,
        crossinline errorCallback: (errorResponse: ErrorResponse?) -> Unit,
        messageOnlyIsFailure: Boolean = true,
    ) where T : JSONConvertable = requestWithStatus<T>(
        url = url,
        body = body,
        responseCallback = { parsed, _ -> responseCallback(parsed) },
        errorCallback = errorCallback,
        messageOnlyIsFailure = messageOnlyIsFailure,
    )

    /**
     * [request], with the HTTP status of the response passed on to
     * [responseCallback], for a caller that can still turn a parsed body into
     * an error.
     */
    private inline fun <reified T> requestWithStatus(
        url: String,
        body: Map<String, Any>?,
        crossinline responseCallback: (response: T?, statusCode: Int) -> Unit,
        crossinline errorCallback: (errorResponse: ErrorResponse?) -> Unit,
        messageOnlyIsFailure: Boolean = true,
    ) where T : JSONConvertable {

        val requestBuilder = Request.Builder()
            .url(url)

        if (body != null) {
            val requestBody =
                Gson().toJson(body).toRequestBody("application/json".toMediaTypeOrNull())
            requestBuilder.post(requestBody)
        }

        val request = requestBuilder.build()

        val call = client.newCall(request)
        call.enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                val onError = redacting(call) { errorCallback(it) }
                val json = readBody(call, response) { onError(it) } ?: return

                acceptJson(response.code, response.header("Content-Type"), json, onError, { body ->
                    if (T::class.java == ZBFileStatusResponse::class.java && !fileStatusHasResult(body)) {
                        throw WrongShapeException()
                    }
                    body.toObject<T>()
                }, messageOnlyIsFailure = messageOnlyIsFailure) {
                    responseCallback(it, response.code)
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                errorCallback(transportError(call, e))
            }
        })
    }

    private inline fun <reified T> requestFormPost(
        url: String,
        formFields: Map<String, String>,
        crossinline responseCallback: (response: T?) -> Unit,
        crossinline errorCallback: (errorResponse: ErrorResponse?) -> Unit,
        messageOnlyIsFailure: Boolean = true,
    ) where T : JSONConvertable {

        val formBuilder = FormBody.Builder()
        for ((name, value) in formFields) {
            formBuilder.add(name, value)
        }

        val request = Request.Builder()
            .url(url)
            .post(formBuilder.build())
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                val onError = redacting(call) { errorCallback(it) }
                val json = readBody(call, response) { onError(it) } ?: return

                acceptJson(response.code, response.header("Content-Type"), json, onError, { it.toObject<T>() }, messageOnlyIsFailure = messageOnlyIsFailure) {
                    responseCallback(it)
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                errorCallback(transportError(call, e))
            }
        })
    }

    @JvmSynthetic
    internal fun priority3ApiKey(): String? = apiKey

    @JvmSynthetic
    internal fun priority3ApiBaseUrl(): String = apiBaseUrl

    @JvmSynthetic
    internal fun priority3BulkApiBaseUrl(): String = bulkApiBaseUrl

    @JvmSynthetic
    internal fun priority3BulkApiRootUrl(): String = bulkApiRootUrl

    @JvmSynthetic
    internal fun priority3ListEvaluatorBaseUrl(): String = listEvaluatorBaseUrl

    /**
     * send-evaluated-file is the third leg of the List Evaluator flow and sits
     * one path segment above [listEvaluatorBaseUrl], so it is resolved against
     * that base. Built from [bulkApiBaseUrl] instead it would go to a different
     * host than the upload and the result whenever the List Evaluator base is
     * overridden.
     */
    @JvmSynthetic
    internal fun priority3SendEvaluatedFileUrl(): String {
        val resolved = listEvaluatorBaseUrl.trimEnd('/').toHttpUrlOrNull()
            ?.resolve("send-evaluated-file/")
        return resolved?.toString() ?: "$bulkApiBaseUrl/send-evaluated-file/"
    }

    @JvmSynthetic
    internal fun priority3InboxPlacementBaseUrl(): String = inboxPlacementBaseUrl

    /**
     * Overrides the list evaluator base URL. It is a separate host rather than
     * a path built from the bulk base, so [initialize] alone does not change it.
     * It moves the whole flow: the upload, the result and send-evaluated-file.
     */
    fun setListEvaluatorBaseUrl(url: String) {
        require(isAllowedApiBaseUrl(url)) { "listEvaluatorBaseUrl must be an https:// URL" }
        listEvaluatorBaseUrl = url.trimEnd('/')
    }

    /** Overrides the Inbox Placement Tester base URL. See [setListEvaluatorBaseUrl]. */
    fun setInboxPlacementBaseUrl(url: String) {
        require(isAllowedApiBaseUrl(url)) { "inboxPlacementBaseUrl must be an https:// URL" }
        inboxPlacementBaseUrl = url.trimEnd('/')
    }

    @JvmSynthetic
    internal fun priority3EmailFinderBaseUrl(): String = "$bulkApiRootUrl/email-finder"

    @JvmSynthetic
    internal fun priority3DomainSearchBaseUrl(): String = "$bulkApiRootUrl/domain-search"

    @JvmSynthetic
    internal fun encQuery(value: String): String = enc(value)

    /**
     * Encodes a value as a single path segment.
     *
     * [enc] is form encoding, which turns a space into "+". That is correct in
     * a query string but means a literal plus in a path, so the file id and the
     * Inbox Placement test id use this instead.
     */
    @JvmSynthetic
    internal fun encPathSegment(value: String): String = enc(value).replace("+", "%20")

    @JvmSynthetic
    internal fun priority3Client(): OkHttpClient = client

    @JvmSynthetic
    internal fun <T : JSONConvertable> priority3Get(
        urlPath: String,
        queryParameters: Map<String, String>,
        responseClass: Class<T>,
        responseCallback: (response: T?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        val query = queryParameters.entries.joinToString("&") { (k, v) ->
            "${enc(k)}=${enc(v)}"
        }
        val url = if (query.isEmpty()) urlPath else "$urlPath?$query"
        val request = Request.Builder().url(url).build()
        client.newCall(request).enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                val onError = redacting(call) { errorCallback(it) }
                val json = readBody(call, response) { onError(it) } ?: return
                acceptJson(response.code, response.header("Content-Type"), json, onError, { body ->
                    // The same rule as fileStatus: a file status needs one known field.
                    if (responseClass == ZBFileStatusResponse::class.java && !fileStatusHasResult(body)) {
                        throw WrongShapeException()
                    }
                    (gson.fromJson(body, responseClass) ?: throw WrongShapeException()).also { _ -> StrictTypes.requireFields(responseClass, body) }
                }) {
                    responseCallback(it)
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                errorCallback(transportError(call, e))
            }
        })
    }

    @JvmSynthetic
    internal fun priority3GetJson(
        urlPath: String,
        queryParameters: Map<String, String>,
        responseCallback: (response: JsonElement?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
        messageOnlyIsFailure: Boolean = false,
    ) {
        val query = queryParameters.entries.joinToString("&") { (k, v) ->
            "${enc(k)}=${enc(v)}"
        }
        val url = if (query.isEmpty()) urlPath else "$urlPath?$query"
        val request = Request.Builder().url(url).build()
        client.newCall(request).enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                val onError = redacting(call) { errorCallback(it) }
                val json = readBody(call, response) { onError(it) } ?: return
                acceptJson(response.code, response.header("Content-Type"), json, onError, { parseJsonValue(it) }, messageOnlyIsFailure = messageOnlyIsFailure) {
                    responseCallback(it)
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                errorCallback(transportError(call, e))
            }
        })
    }

    /**
     * One Inbox Placement Tester call.
     *
     * Unlike the rest of the SDK this one takes camelCase JSON bodies and uses
     * PUT and DELETE as well as GET and POST, so it builds the request itself.
     */
    @JvmSynthetic
    internal fun priority3JsonRequest(
        method: String,
        url: String,
        body: Map<String, Any?>?,
        responseCallback: (response: JsonElement?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val builder = Request.Builder().url(url).header("Accept", "application/json")
        // OkHttp's message for a value it cannot write as a header quotes the
        // value, and here that is the key: report a fixed one instead.
        try {
            extraHeaders.forEach { (name, value) -> builder.header(name, value) }
        } catch (e: IllegalArgumentException) {
            errorCallback(ErrorResponse.parseError(API_KEY_HEADER_PROBLEM))
            return
        }
        val payload = body?.let {
            gson.toJson(it).toRequestBody("application/json".toMediaTypeOrNull())
        }
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> if (payload == null) builder.delete() else builder.delete(payload)
            else -> builder.method(method, payload ?: ByteArray(0).toRequestBody(null))
        }
        client.newCall(builder.build()).enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                val onError = redacting(call) { errorCallback(it) }
                val json = readBody(call, response) { onError(it) } ?: return
                // LIVE: DELETE /test/{id} answers 204 No Content with an empty
                // body. An empty 2xx is that success on DELETE only; anywhere
                // else acceptJson reports it as an error with its status. Only a
                // body with nothing in it; a blank one is not JSON.
                if (method == "DELETE" && response.code in 200..299 && json.isEmpty()) {
                    responseCallback(null)
                    return
                }
                acceptJson(response.code, response.header("Content-Type"), json, onError, { parseJsonValue(it) }, messageOnlyIsFailure = false) {
                    responseCallback(it)
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                errorCallback(transportError(call, e))
            }
        })
    }

    @JvmSynthetic
    internal fun priority3FormPostJson(
        url: String,
        formFields: Map<String, String>,
        responseCallback: (response: JsonElement?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        val formBuilder = FormBody.Builder()
        for ((name, value) in formFields) {
            formBuilder.add(name, value)
        }
        val request = Request.Builder().url(url).post(formBuilder.build()).build()
        client.newCall(request).enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                val onError = redacting(call) { errorCallback(it) }
                val json = readBody(call, response) { onError(it) } ?: return
                acceptJson(response.code, response.header("Content-Type"), json, onError, { parseJsonValue(it) }, messageOnlyIsFailure = false) {
                    responseCallback(it)
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                errorCallback(transportError(call, e))
            }
        })
    }

    @JvmSynthetic
    internal fun priority3FormPost(
        url: String,
        formFields: Map<String, String>,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        requestFormPost(url, formFields, responseCallback, errorCallback)
    }

    @JvmSynthetic
    internal fun priority3EnqueueMultipart(
        url: String,
        body: MultipartBody,
        responseCallback: (response: ZBSendFileResponse?) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ) {
        val request = Request.Builder().url(url).post(body).build()
        client.newCall(request).enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                val onError = redacting(call) { errorCallback(it) }
                val json = readBody(call, response) { onError(it) } ?: return
                acceptJson(response.code, response.header("Content-Type"), json, onError, { it.toObject<ZBSendFileResponse>() }) {
                    responseCallback(it)
                }
            }

            override fun onFailure(call: Call, e: IOException) {
                errorCallback(transportError(call, e))
            }
        })
    }

    @JvmSynthetic
    internal fun priority3RawDownloadCallback(
        downloadPath: String,
        responseCallback: (response: ZBGetFileResponse) -> Unit,
        errorCallback: (errorResponse: ErrorResponse?) -> Unit,
    ): Callback = object : Callback {
        override fun onResponse(call: Call, response: Response) {
            val onError = redacting(call) { errorCallback(it) }
            response.use {
                val file = File(downloadPath)
                val error = try {
                    saveDownload(it, file)
                } catch (e: IOException) {
                    transportError(call, e)
                } catch (e: RuntimeException) {
                    transportError(call, IOException(e.message ?: e.javaClass.simpleName))
                }
                if (error != null) {
                    onError(error)
                } else {
                    responseCallback(ZBGetFileResponse(file.path))
                }
            }
        }

        override fun onFailure(call: Call, e: IOException) {
            errorCallback(transportError(call, e))
        }
    }
}

internal class SdkState {
    @get:JvmSynthetic
    @set:JvmSynthetic
    var apiKey: String? = null
    @get:JvmSynthetic
    @set:JvmSynthetic
    var apiKeyProblem: String? = null
    @get:JvmSynthetic
    @set:JvmSynthetic
    @field:JvmSynthetic
    lateinit var client: OkHttpClient
    @get:JvmSynthetic
    @set:JvmSynthetic
    var transportInterceptor: Interceptor? = null
    @get:JvmSynthetic
    @set:JvmSynthetic
    var apiBaseUrl = "https://api.zerobounce.net/v2"
    @get:JvmSynthetic
    @set:JvmSynthetic
    var bulkApiBaseUrl = "https://bulkapi.zerobounce.net/v2"
    @get:JvmSynthetic
    @set:JvmSynthetic
    var bulkApiScoringBaseUrl = "https://bulkapi.zerobounce.net/v2/scoring"
    @get:JvmSynthetic
    @set:JvmSynthetic
    var bulkApiRootUrl = "https://bulkapi.zerobounce.net"

    // The list evaluator and the Inbox Placement Tester have their own base
    // URLs, not paths built from the bulk one. Overriding apiBaseUrl alone
    // leaves them pointing at the live API.
    @get:JvmSynthetic
    @set:JvmSynthetic
    var listEvaluatorBaseUrl = "https://bulkapi.zerobounce.net/v2/listevaluator"
    @get:JvmSynthetic
    @set:JvmSynthetic
    var inboxPlacementBaseUrl = "https://bulkapi.zerobounce.net/api/ipt"
}
