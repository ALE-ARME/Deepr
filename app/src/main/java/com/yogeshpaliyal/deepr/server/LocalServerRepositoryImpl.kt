package com.yogeshpaliyal.deepr.server

import android.content.Context
import android.content.res.Configuration
import android.net.wifi.WifiManager
import android.util.Log
import com.yogeshpaliyal.deepr.BuildConfig
import com.yogeshpaliyal.deepr.DeeprQueries
import com.yogeshpaliyal.deepr.R
import com.yogeshpaliyal.deepr.Tags
import com.yogeshpaliyal.deepr.analytics.AnalyticsManager
import com.yogeshpaliyal.deepr.caldav.CalDavSyncManager
import com.yogeshpaliyal.deepr.data.NetworkRepository
import com.yogeshpaliyal.deepr.preference.AppPreferenceDataStore
import com.yogeshpaliyal.deepr.util.LanguageUtil
import com.yogeshpaliyal.deepr.viewmodel.AccountViewModel
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLProtocol
import io.ktor.http.isSuccess
import io.ktor.http.path
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.request.uri
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Implementation of [LocalServerRepository] that runs an embedded Ktor server
 * to provide a web interface and API for managing links and profiles.
 */
open class LocalServerRepositoryImpl(
    private val context: Context,
    private val deeprQueries: DeeprQueries,
    private val httpClient: HttpClient,
    private val accountViewModel: AccountViewModel,
    private val networkRepository: NetworkRepository,
    private val analyticsManager: AnalyticsManager,
    private val preferenceDataStore: AppPreferenceDataStore,
) : LocalServerRepository {
    companion object {
        /**
         * Cache for generated HTML content indexed by [Locale].
         */
        private val htmlCache = java.util.concurrent.ConcurrentHashMap<Locale, String>()

        private fun notifyCalDavChanged() {
            org.koin.core.context.GlobalContext
                .getOrNull()
                ?.getOrNull<CalDavSyncManager>()
                ?.onLocalDataChanged()
        }
    }

    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? =
        null

    private val _isRunning = MutableStateFlow(false)
    private var isStarting = false
    private var serverSecret: String = ""

    /**
     * [StateFlow] indicating whether the server is currently running.
     */
    override val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _serverUrl = MutableStateFlow<String?>(null)

    /**
     * [StateFlow] providing the URL where the server is accessible.
     */
    override val serverUrl: StateFlow<String?> = _serverUrl.asStateFlow()

    private val _serverPort = MutableStateFlow(8080)

    /**
     * [StateFlow] providing the current server port.
     */
    override val serverPort: StateFlow<Int> = _serverPort.asStateFlow()

    private val _serverInactivityTimeoutMinutes = MutableStateFlow(0)

    /**
     * [StateFlow] providing the inactivity timeout in minutes before auto-shutdown (0 = disabled).
     */
    override val serverInactivityTimeoutMinutes: StateFlow<Int> =
        _serverInactivityTimeoutMinutes.asStateFlow()

    private val _serverPassword = MutableStateFlow("")

    /**
     * [StateFlow] providing the configured server password (empty string = no password required).
     */
    override val serverPassword: StateFlow<String> = _serverPassword.asStateFlow()

    private val lastActivityTime = AtomicLong(0L)
    private var inactivityJob: Job? = null

    private val _qrCodeData = MutableStateFlow<String?>(null)

    /**
     * [StateFlow] providing the JSON data for generating a QR code to connect to the server.
     */
    override val qrCodeData: StateFlow<String?> = _qrCodeData

    init {
        // Load saved port on initialization
        CoroutineScope(Dispatchers.IO).launch {
            preferenceDataStore.getServerPort.collect { portString ->
                val port = portString.toIntOrNull()
                if (port != null && port in 1024..65535) {
                    _serverPort.update { port }
                } else {
                    _serverPort.update { 8080 }
                }
            }
        }
        // Load saved inactivity timeout on initialization
        CoroutineScope(Dispatchers.IO).launch {
            preferenceDataStore.getServerInactivityTimeoutMinutes.collect { timeout ->
                _serverInactivityTimeoutMinutes.update { timeout }
            }
        }
        // Load saved server password on initialization
        CoroutineScope(Dispatchers.IO).launch {
            preferenceDataStore.getServerPassword.collect { pwd ->
                _serverPassword.update { pwd }
            }
        }
    }

    /**
     * Sets the server port and persists it to preferences.
     * @param port The port number (must be between 1024 and 65535).
     */
    override suspend fun setServerPort(port: Int) {
        if (port in 1024..65535) {
            _serverPort.update { port }
            preferenceDataStore.setServerPort(port.toString())
        }
    }

    /**
     * Sets the server inactivity timeout in minutes and persists it to preferences.
     * @param minutes The timeout in minutes (0 means disabled).
     */
    override suspend fun setServerInactivityTimeoutMinutes(minutes: Int) {
        val validMinutes = minutes.coerceAtLeast(0)
        _serverInactivityTimeoutMinutes.update { validMinutes }
        preferenceDataStore.setServerInactivityTimeoutMinutes(validMinutes)
    }

    /**
     * Sets the server password and persists it to preferences.
     * @param password The password (empty string disables password protection).
     */
    override suspend fun setServerPassword(password: String) {
        val trimmed = password.trim()
        _serverPassword.update { trimmed }
        preferenceDataStore.setServerPassword(trimmed)
    }

    /**
     * Starts the embedded Ktor server on the specified port.
     * @param port The port to listen on.
     */
    override suspend fun startServer(port: Int) {
        if (isRunning.value || isStarting) {
            Log.d("LocalServer", "Server is already running or starting")
            return
        }
        isStarting = true

        serverSecret =
            java.util.UUID
                .randomUUID()
                .toString()
        try {
            // Clean up any stale server instance left over from a previous run
            try {
                server?.stop(500, 1000)
            } catch (_: Exception) {
            }
            server = null

            // The server binds to all interfaces (0.0.0.0), so it accepts requests on any
            // network (Wi-Fi or mobile data). The resolved IP address is only used to build
            // the display URL; when no usable interface is found we still start the server
            // instead of aborting, falling back to localhost for the URL.
            val ipAddress = getIpAddress() ?: "127.0.0.1"
            server =
                embeddedServer(CIO, host = "0.0.0.0", port = port) {
                    val activityTrackerPlugin =
                        createApplicationPlugin(name = "ActivityTracker") {
                            onCall { call ->
                                val path = call.request.uri.substringBefore("?")
                                if (!path.startsWith("/api/auth/status")) {
                                    if (!path.startsWith("/api/") || isAuthorized(call)) {
                                        recordActivity()
                                    }
                                }
                            }
                        }
                    install(activityTrackerPlugin)

                    install(ContentNegotiation) {
                        json(
                            Json {
                                prettyPrint = true
                                isLenient = true
                                ignoreUnknownKeys = true
                            },
                        )
                    }

                    intercept(ApplicationCallPipeline.Plugins) {
                        val currentCall = context
                        val path = currentCall.request.uri.substringBefore("?")
                        if (path.startsWith("/api/") &&
                            !path.startsWith("/api/auth/") &&
                            !path.startsWith("/api/transfer/")
                        ) {
                            if (!isAuthorized(currentCall)) {
                                currentCall.respond(
                                    HttpStatusCode.Unauthorized,
                                    ErrorResponse(
                                        "Unauthorized: Password required. Provide Authorization: Bearer <password> or X-Server-Password header.",
                                    ),
                                )
                                finish()
                            }
                        }
                    }

                    routing {
                        get("/api/auth/status") {
                            call.respond(
                                HttpStatusCode.OK,
                                AuthStatusResponse(
                                    requiresPassword = _serverPassword.value.isNotBlank(),
                                    authenticated = isAuthorized(call),
                                ),
                            )
                        }

                        post("/api/auth/login") {
                            try {
                                val configuredPassword = _serverPassword.value
                                if (configuredPassword.isBlank()) {
                                    call.respond(
                                        HttpStatusCode.OK,
                                        AuthLoginResponse(
                                            success = true,
                                            message = "No password required",
                                        ),
                                    )
                                    return@post
                                }

                                if (isAuthorized(call)) {
                                    call.respond(
                                        HttpStatusCode.OK,
                                        AuthLoginResponse(
                                            success = true,
                                            message = "Authenticated",
                                        ),
                                    )
                                    return@post
                                }

                                val body =
                                    try {
                                        call.receive<LoginRequest>()
                                    } catch (_: Exception) {
                                        null
                                    }
                                if (body != null && body.password == configuredPassword) {
                                    call.respond(
                                        HttpStatusCode.OK,
                                        AuthLoginResponse(
                                            success = true,
                                            message = "Authenticated",
                                        ),
                                    )
                                } else {
                                    call.respond(
                                        HttpStatusCode.Unauthorized,
                                        AuthLoginResponse(
                                            success = false,
                                            error = "Invalid password",
                                        ),
                                    )
                                }
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error during login check", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error checking password: ${e.message}"),
                                )
                            }
                        }
                        get("/") {
                            try {
                                val languageCode = preferenceDataStore.getLanguageCode.first()
                                val localizedContext = LanguageUtil.updateLocale(context, languageCode)
                                val locale =
                                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                                        localizedContext.resources.configuration.locales[0]
                                    } else {
                                        @Suppress("DEPRECATION")
                                        localizedContext.resources.configuration.locale
                                    }
                                val cachedHtmlContent = htmlCache[locale]
                                if (cachedHtmlContent != null) {
                                    call.respondText(cachedHtmlContent, ContentType.Text.Html)
                                    return@get
                                }

                                var htmlContent =
                                    context.assets
                                        .open("index.html")
                                        .bufferedReader()
                                        .use { it.readText() }

                                if (htmlContent.contains("{{WEB_")) {
                                    // Replace placeholders with translations
                                    val placeholders =
                                        mapOf(
                                            "{{WEB_TITLE}}" to R.string.web_title,
                                            "{{WEB_SUBTITLE}}" to R.string.web_subtitle,
                                            "{{WEB_PROFILE_LABEL}}" to R.string.web_profile_label,
                                            "{{WEB_NEW_PROFILE}}" to R.string.web_new_profile,
                                            "{{WEB_ADD_NEW_LINK}}" to R.string.web_add_new_link,
                                            "{{WEB_LINK_URL}}" to R.string.web_link_url,
                                            "{{WEB_LINK_NAME}}" to R.string.web_link_name,
                                            "{{WEB_OPTIONAL}}" to R.string.web_optional,
                                            "{{WEB_NOTES_OPTIONAL}}" to R.string.web_notes_optional,
                                            "{{WEB_TAGS_OPTIONAL}}" to R.string.web_tags_optional,
                                            "{{WEB_ADD_LINK_BUTTON}}" to R.string.web_add_link_button,
                                            "{{WEB_YOUR_LINKS}}" to R.string.web_your_links,
                                            "{{WEB_REFRESH}}" to R.string.web_refresh,
                                            "{{WEB_SEARCH_PLACEHOLDER}}" to R.string.web_search_placeholder,
                                            "{{WEB_ALL_TAGS}}" to R.string.web_all_tags,
                                            "{{WEB_SORT_DATE}}" to R.string.web_sort_date,
                                            "{{WEB_SORT_NAME}}" to R.string.web_sort_name,
                                            "{{WEB_SORT_OPENS}}" to R.string.web_sort_opens,
                                            "{{WEB_CLEAR}}" to R.string.web_clear,
                                            "{{WEB_LOADING_LINKS}}" to R.string.web_loading_links,
                                            "{{WEB_LOADING_DESCRIPTION}}" to R.string.web_loading_description,
                                            "{{WEB_CREATE_PROFILE_TITLE}}" to R.string.web_create_profile_title,
                                            "{{WEB_PROFILE_NAME_LABEL}}" to R.string.web_profile_name_label,
                                            "{{WEB_CANCEL}}" to R.string.web_cancel,
                                            "{{WEB_CREATE_PROFILE_BUTTON}}" to R.string.web_create_profile_button,
                                            "{{WEB_STATUS_CREATING}}" to R.string.web_status_creating,
                                            "{{WEB_STATUS_ADDED}}" to R.string.web_status_added,
                                            "{{WEB_STATUS_ERROR}}" to R.string.web_status_error,
                                            "{{WEB_SUCCESS_LINK_ADDED}}" to R.string.web_success_link_added,
                                            "{{WEB_ERROR_ADD_LINK}}" to R.string.web_error_add_link,
                                            "{{WEB_ERROR_LOADING}}" to R.string.web_error_loading,
                                            "{{WEB_ERROR_REFRESH}}" to R.string.web_error_refresh,
                                            "{{WEB_ERROR_FETCH}}" to R.string.web_error_fetch,
                                            "{{WEB_MSG_SWITCHED}}" to R.string.web_msg_switched,
                                            "{{WEB_MSG_FILTERED}}" to R.string.web_msg_filtered,
                                            "{{WEB_MSG_FILTERS_CLEARED}}" to R.string.web_msg_filters_cleared,
                                            "{{WEB_NO_LINKS}}" to R.string.web_no_links,
                                            "{{WEB_NO_LINKS_DESCRIPTION}}" to R.string.web_no_links_description,
                                            "{{WEB_NO_MATCHING}}" to R.string.web_no_matching,
                                            "{{WEB_NO_MATCHING_DESCRIPTION}}" to R.string.web_no_matching_description,
                                            "{{WEB_OPEN_LINK}}" to R.string.web_open_link,
                                            "{{WEB_OPENS}}" to R.string.web_opens,
                                            "{{WEB_LINK_URL_PLACEHOLDER}}" to R.string.link_placeholder,
                                            "{{WEB_LINK_NAME_PLACEHOLDER}}" to R.string.enter_link_name,
                                            "{{WEB_NOTES_PLACEHOLDER}}" to R.string.enter_notes,
                                            "{{WEB_TAGS_PLACEHOLDER}}" to R.string.web_tags_optional,
                                            "{{WEB_PROFILE_PLACEHOLDER}}" to R.string.enter_profile_name,
                                            "{{WEB_UNKNOWN}}" to R.string.unknown,
                                        )

                                    placeholders.forEach { (placeholder, resId) ->
                                        htmlContent = htmlContent.replace(placeholder, localizedContext.getString(resId))
                                    }
                                }

                                htmlCache[locale] = htmlContent
                                call.respondText(htmlContent, ContentType.Text.Html)
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error reading HTML asset", e)
                                call.respondText(
                                    """
                                    <html>
                                    <body>
                                        <h1>Deepr Server</h1>
                                        <p>Error loading interface. Please check server logs.</p>
                                    </body>
                                    </html>
                                    """.trimIndent(),
                                    ContentType.Text.Html,
                                )
                            }
                        }

                        get("/api/profiles") {
                            try {
                                val archivedParam = call.request.queryParameters["archived"]?.toLongOrNull()
                                val profiles = deeprQueries.getAllProfiles().executeAsList()
                                val response =
                                    profiles
                                        .filter { it.isPrivate == 0L && (archivedParam == null || it.isArchived == archivedParam) }
                                        .map { profile ->
                                            ProfileResponse(
                                                id = profile.id,
                                                name = profile.name,
                                                createdAt = profile.createdAt,
                                                priority = profile.priority,
                                                isArchived = profile.isArchived,
                                            )
                                        }
                                call.respond(HttpStatusCode.OK, response)
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error getting profiles", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error getting profiles: ${e.message}"),
                                )
                            }
                        }

                        post("/api/profiles") {
                            try {
                                val request = call.receive<AddProfileRequest>()
                                val trimmedName = request.name.trim()
                                if (trimmedName.isBlank()) {
                                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Profile name cannot be blank"))
                                    return@post
                                }
                                val existing = deeprQueries.getProfileByName(trimmedName, 0L).executeAsOneOrNull()
                                if (existing != null) {
                                    call.respond(HttpStatusCode.Conflict, ErrorResponse("Profile already exists"))
                                    return@post
                                }
                                deeprQueries.transaction {
                                    if (request.priority != null) {
                                        deeprQueries.shiftProfilePriorities(request.priority)
                                        deeprQueries.insertProfileWithPriority(trimmedName, request.priority, 0L)
                                    } else {
                                        deeprQueries.insertProfileAutoPriority(trimmedName, 0L)
                                    }
                                    if (request.isArchived == true) {
                                        deeprQueries.getProfileByName(trimmedName, 0L).executeAsOneOrNull()?.let { created ->
                                            deeprQueries.updateProfileArchived(1L, created.id)
                                        }
                                    }
                                }
                                notifyCalDavChanged()
                                call.respond(
                                    HttpStatusCode.Created,
                                    SuccessResponse("Profile created successfully"),
                                )
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error creating profile", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error creating profile: ${e.message}"),
                                )
                            }
                        }

                        put("/api/profiles/{id}") {
                            try {
                                val id = call.parameters["id"]?.toLongOrNull()
                                if (id == null) {
                                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Invalid profile ID"))
                                    return@put
                                }
                                val existing = deeprQueries.getProfileById(id).executeAsOneOrNull()
                                if (existing == null) {
                                    call.respond(HttpStatusCode.NotFound, ErrorResponse("Profile not found"))
                                    return@put
                                }
                                if (existing.isPrivate == 1L) {
                                    call.respond(
                                        HttpStatusCode.Forbidden,
                                        ErrorResponse("Private profiles are not accessible from the web interface."),
                                    )
                                    return@put
                                }

                                val request = call.receive<UpdateProfileRequest>()
                                val newName = request.name?.trim() ?: existing.name
                                if (newName.isBlank()) {
                                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Profile name cannot be blank"))
                                    return@put
                                }
                                val duplicate = deeprQueries.getProfileByName(newName, 0L).executeAsOneOrNull()
                                if (duplicate != null && duplicate.id != id) {
                                    call.respond(HttpStatusCode.Conflict, ErrorResponse("Profile name already exists"))
                                    return@put
                                }

                                deeprQueries.transaction {
                                    if (newName != existing.name) {
                                        deeprQueries.updateProfile(newName, existing.themeMode, existing.colorTheme, id)
                                    }
                                    request.priority?.let { newPriority ->
                                        deeprQueries.updateProfilePriority(newPriority, id)
                                    }
                                    request.isArchived?.let { archived ->
                                        deeprQueries.updateProfileArchived(if (archived) 1L else 0L, id)
                                    }
                                }
                                notifyCalDavChanged()
                                val updated = deeprQueries.getProfileById(id).executeAsOne()
                                call.respond(
                                    HttpStatusCode.OK,
                                    ProfileResponse(
                                        id = updated.id,
                                        name = updated.name,
                                        createdAt = updated.createdAt,
                                        priority = updated.priority,
                                        isArchived = updated.isArchived,
                                    ),
                                )
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error updating profile", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error updating profile: ${e.message}"),
                                )
                            }
                        }

                        delete("/api/profiles/{id}") {
                            try {
                                val id = call.parameters["id"]?.toLongOrNull()
                                if (id == null) {
                                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Invalid profile ID"))
                                    return@delete
                                }
                                val profile = deeprQueries.getProfileById(id).executeAsOneOrNull()
                                if (profile == null) {
                                    call.respond(HttpStatusCode.NotFound, ErrorResponse("Profile not found"))
                                    return@delete
                                }
                                if (profile.isPrivate == 1L) {
                                    call.respond(
                                        HttpStatusCode.Forbidden,
                                        ErrorResponse("Private profiles are not accessible from the web interface."),
                                    )
                                    return@delete
                                }
                                val nonPrivateCount =
                                    deeprQueries
                                        .getAllProfiles()
                                        .executeAsList()
                                        .count { it.isPrivate == 0L }
                                if (nonPrivateCount <= 1) {
                                    call.respond(
                                        HttpStatusCode.BadRequest,
                                        ErrorResponse("Cannot delete the last remaining profile."),
                                    )
                                    return@delete
                                }
                                deeprQueries.transaction {
                                    // Tags bound to this profile go away with it, global ones stay
                                    deeprQueries.deleteTagsForProfile(id)
                                    deeprQueries.deleteProfile(id)
                                }
                                notifyCalDavChanged()
                                call.respond(HttpStatusCode.OK, SuccessResponse("Profile deleted successfully"))
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error deleting profile", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error deleting profile: ${e.message}"),
                                )
                            }
                        }

                        get("/api/links") {
                            try {
                                val globalParam = call.request.queryParameters["global"] == "1"
                                val profileIdParam = call.request.queryParameters["profileId"]
                                val allNonPrivateProfiles =
                                    deeprQueries
                                        .getAllProfiles()
                                        .executeAsList()
                                        .filter { it.isPrivate == 0L }
                                val profileMap = allNonPrivateProfiles.associateBy { it.id }

                                val isGlobal = globalParam || profileIdParam == "0"
                                val profileId =
                                    if (isGlobal) {
                                        0L
                                    } else if (profileIdParam == null) {
                                        allNonPrivateProfiles.firstOrNull { it.isArchived == 0L }?.id
                                            ?: allNonPrivateProfiles.firstOrNull()?.id
                                            ?: 1L
                                    } else {
                                        val parsedId = profileIdParam.toLongOrNull()
                                        if (parsedId == null || parsedId < 0) {
                                            call.respond(
                                                HttpStatusCode.BadRequest,
                                                ErrorResponse("Invalid profileId: $profileIdParam"),
                                            )
                                            return@get
                                        }
                                        parsedId
                                    }

                                if (!isGlobal) {
                                    val profile = deeprQueries.getProfileById(profileId).executeAsOneOrNull()
                                    if (profile != null && profile.isPrivate == 1L) {
                                        call.respond(
                                            HttpStatusCode.Forbidden,
                                            ErrorResponse("Private profiles are not accessible from the web interface."),
                                        )
                                        return@get
                                    }
                                }

                                val links =
                                    deeprQueries
                                        .getLinksAndTags(
                                            if (isGlobal) 1L else 0L,
                                            profileId,
                                            "",
                                            "",
                                            "",
                                            "",
                                            -1L,
                                            -1L,
                                            "",
                                            "",
                                            "DESC",
                                            "createdAt",
                                            "DESC",
                                            "createdAt",
                                        ).executeAsList()
                                val response =
                                    links.map { link ->
                                        LinkResponse(
                                            id = link.id,
                                            link = link.link,
                                            name = link.name,
                                            createdAt = link.createdAt,
                                            isFavourite = link.isFavourite,
                                            openedCount = link.openedCount,
                                            notes = link.notes,
                                            thumbnail = link.thumbnail,
                                            targetApp = link.targetApp,
                                            profileId = link.profileId,
                                            profileName = profileMap[link.profileId]?.name ?: "",
                                            tags =
                                                link.tagsNames
                                                    ?.split(", ")
                                                    ?.filter { it.isNotEmpty() } ?: emptyList(),
                                        )
                                    }
                                call.respond(HttpStatusCode.OK, response)
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error getting links", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error getting links: ${e.message}"),
                                )
                            }
                        }

                        post("/api/links") {
                            try {
                                val request = call.receive<AddLinkRequest>()

                                var finalProfileId = request.profileId
                                val isPrivate = 0L
                                if (!request.profileName.isNullOrBlank()) {
                                    val dbProfile =
                                        deeprQueries
                                            .getProfileByName(
                                                request.profileName.trim(),
                                                isPrivate,
                                            ).executeAsOneOrNull()
                                    if (dbProfile != null) {
                                        finalProfileId = dbProfile.id
                                    } else {
                                        deeprQueries.insertProfileAutoPriority(request.profileName.trim(), isPrivate)
                                        val newProfile =
                                            deeprQueries
                                                .getProfileByName(
                                                    request.profileName.trim(),
                                                    isPrivate,
                                                ).executeAsOneOrNull()
                                        if (newProfile != null) {
                                            finalProfileId = newProfile.id
                                        }
                                    }
                                }

                                val profile = deeprQueries.getProfileById(finalProfileId).executeAsOneOrNull()
                                if (profile != null && profile.isPrivate == 1L) {
                                    call.respond(
                                        HttpStatusCode.Forbidden,
                                        ErrorResponse("Private profiles are not accessible from the web interface."),
                                    )
                                    return@post
                                }

                                val mergedTags = mutableListOf<TagData>()
                                mergedTags.addAll(request.tags)
                                request.tagNames?.forEach { name ->
                                    if (name.isNotBlank()) {
                                        mergedTags.add(TagData(0L, name.trim()))
                                    }
                                }

                                val resolvedLinkName = request.name.trim().ifBlank { request.link.trim() }
                                deeprQueries.transaction {
                                    deeprQueries.insertDeepr(
                                        request.link,
                                        resolvedLinkName,
                                        0L,
                                        request.notes,
                                        "",
                                        if (request.isFavourite) 1L else 0L,
                                        finalProfileId,
                                        request.targetApp,
                                    )
                                    val newLinkId = deeprQueries.lastInsertRowId().executeAsOne()
                                    mergedTags.forEach { tagData ->
                                        val isTagGlobal = tagData.isTagGlobal()
                                        val pIds =
                                            tagData.resolveProfileIds().filter { pId ->
                                                deeprQueries.getProfileById(pId).executeAsOneOrNull()?.isPrivate == 0L
                                            }
                                        deeprQueries.insertTag(tagData.name, isPrivate, if (isTagGlobal) 1L else 0L)
                                        val tag = deeprQueries.getTagByName(tagData.name, isPrivate).executeAsOne()
                                        if (!isTagGlobal) {
                                            pIds.forEach { pId ->
                                                deeprQueries.insertTagProfile(tag.id, pId)
                                            }
                                        }
                                        deeprQueries.addTagToLink(linkId = newLinkId, tagId = tag.id)
                                    }
                                }
                                notifyCalDavChanged()
                                call.respond(
                                    HttpStatusCode.Created,
                                    SuccessResponse("Link added successfully"),
                                )
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error adding link", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error adding link: ${e.message}"),
                                )
                            }
                        }

                        put("/api/links/{id}") {
                            try {
                                val id = call.parameters["id"]?.toLongOrNull()
                                if (id == null) {
                                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Invalid link ID"))
                                    return@put
                                }
                                val request = call.receive<AddLinkRequest>()
                                val isPrivate = 0L

                                // Verify that the link exists and is accessible
                                val targetLink = deeprQueries.getDeeprById(id).executeAsOneOrNull()
                                if (targetLink == null) {
                                    call.respond(HttpStatusCode.NotFound, ErrorResponse("Link not found"))
                                    return@put
                                }
                                val linkProfile = deeprQueries.getProfileById(targetLink.profileId).executeAsOneOrNull()
                                if (linkProfile != null && linkProfile.isPrivate == 1L) {
                                    call.respond(
                                        HttpStatusCode.Forbidden,
                                        ErrorResponse("Private profiles are not accessible from the web interface."),
                                    )
                                    return@put
                                }

                                val thumbnail = targetLink.thumbnail

                                var finalProfileId = request.profileId
                                if (!request.profileName.isNullOrBlank()) {
                                    val dbProfile =
                                        deeprQueries
                                            .getProfileByName(
                                                request.profileName.trim(),
                                                isPrivate,
                                            ).executeAsOneOrNull()
                                    if (dbProfile != null) {
                                        finalProfileId = dbProfile.id
                                    } else {
                                        deeprQueries.insertProfileAutoPriority(request.profileName.trim(), isPrivate)
                                        val newProfile =
                                            deeprQueries
                                                .getProfileByName(
                                                    request.profileName.trim(),
                                                    isPrivate,
                                                ).executeAsOneOrNull()
                                        if (newProfile != null) {
                                            finalProfileId = newProfile.id
                                        }
                                    }
                                }

                                val profile = deeprQueries.getProfileById(finalProfileId).executeAsOneOrNull()
                                if (profile != null && profile.isPrivate == 1L) {
                                    call.respond(
                                        HttpStatusCode.Forbidden,
                                        ErrorResponse("Private profiles are not accessible from the web interface."),
                                    )
                                    return@put
                                }

                                val mergedEditTags = mutableListOf<TagData>()
                                mergedEditTags.addAll(request.tags)
                                request.tagNames?.forEach { name ->
                                    if (name.isNotBlank()) {
                                        mergedEditTags.add(TagData(0L, name.trim()))
                                    }
                                }
                                val resolvedEditName = request.name.trim().ifBlank { request.link.trim() }

                                deeprQueries.transaction {
                                    deeprQueries.updateDeeplink(
                                        request.link,
                                        resolvedEditName,
                                        request.notes,
                                        thumbnail,
                                        if (request.isFavourite) 1L else 0L,
                                        finalProfileId,
                                        request.targetApp,
                                        id,
                                    )
                                    deeprQueries.deleteLinkRelations(id)
                                    mergedEditTags.forEach { tagData ->
                                        val isTagGlobal = tagData.isTagGlobal()
                                        val pIds =
                                            tagData.resolveProfileIds().filter { pId ->
                                                deeprQueries.getProfileById(pId).executeAsOneOrNull()?.isPrivate == 0L
                                            }
                                        deeprQueries.insertTag(tagData.name, isPrivate, if (isTagGlobal) 1L else 0L)
                                        val tag =
                                            deeprQueries
                                                .getTagByName(tagData.name, isPrivate)
                                                .executeAsOne()
                                        if (!isTagGlobal) {
                                            pIds.forEach { pId ->
                                                deeprQueries.insertTagProfile(tag.id, pId)
                                            }
                                        }
                                        deeprQueries.addTagToLink(linkId = id, tagId = tag.id)
                                    }
                                }
                                notifyCalDavChanged()
                                call.respond(HttpStatusCode.OK, SuccessResponse("Link updated successfully"))
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error updating link", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error updating link: ${e.message}"),
                                )
                            }
                        }

                        delete("/api/links/{id}") {
                            try {
                                val id = call.parameters["id"]?.toLongOrNull()
                                if (id == null) {
                                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Invalid link ID"))
                                    return@delete
                                }

                                val targetLink = deeprQueries.getDeeprById(id).executeAsOneOrNull()
                                if (targetLink != null) {
                                    val linkProfile = deeprQueries.getProfileById(targetLink.profileId).executeAsOneOrNull()
                                    if (linkProfile != null && linkProfile.isPrivate == 1L) {
                                        call.respond(
                                            HttpStatusCode.Forbidden,
                                            ErrorResponse("Private profiles are not accessible from the web interface."),
                                        )
                                        return@delete
                                    }
                                }

                                val tagsToDelete = mutableListOf<Long>()
                                deeprQueries.getTagsForLink(id).executeAsList().forEach { tag ->
                                    val linkCount = deeprQueries.hasTagLinks(tag.id).executeAsOne()
                                    if (linkCount == 1L) {
                                        tagsToDelete.add(tag.id)
                                    }
                                }

                                deeprQueries.transaction {
                                    deeprQueries.deleteDeeprById(id)
                                    deeprQueries.deleteLinkRelations(id)
                                    tagsToDelete.forEach { tagId ->
                                        deeprQueries.deleteTag(tagId)
                                    }
                                }
                                notifyCalDavChanged()
                                call.respond(HttpStatusCode.OK, SuccessResponse("Link deleted successfully"))
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error deleting link", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error deleting link: ${e.message}"),
                                )
                            }
                        }

                        get("/api/tags") {
                            try {
                                val profileIdParam = call.request.queryParameters["profileId"]
                                val requestedProfileId = profileIdParam?.toLongOrNull()
                                if (profileIdParam != null && (requestedProfileId == null || requestedProfileId < 0)) {
                                    call.respond(
                                        HttpStatusCode.BadRequest,
                                        ErrorResponse("Invalid profileId: $profileIdParam"),
                                    )
                                    return@get
                                }

                                val effectiveProfileId = requestedProfileId?.takeIf { it > 0 }
                                if (effectiveProfileId != null) {
                                    val profile = deeprQueries.getProfileById(effectiveProfileId).executeAsOneOrNull()
                                    if (profile != null && profile.isPrivate == 1L) {
                                        call.respond(
                                            HttpStatusCode.Forbidden,
                                            ErrorResponse("Private profiles are not accessible from the web interface."),
                                        )
                                        return@get
                                    }
                                }

                                val isPrivate = 0L
                                val allTags = deeprQueries.getAllTagsWithCount(isPrivate = isPrivate).executeAsList()
                                val tagProfilesList = deeprQueries.getAllTagProfiles().executeAsList()
                                val tagProfilesMap = tagProfilesList.groupBy({ it.tagId }, { it.profileId })
                                val filteredTags =
                                    if (effectiveProfileId != null) {
                                        allTags.filter { tag ->
                                            val pIds = tagProfilesMap[tag.id] ?: emptyList()
                                            tag.isGlobal == 1L || pIds.contains(effectiveProfileId)
                                        }
                                    } else {
                                        allTags
                                    }
                                val response =
                                    filteredTags.map { tag ->
                                        val pIds = tagProfilesMap[tag.id] ?: emptyList()
                                        TagResponse(
                                            id = tag.id,
                                            name = tag.name,
                                            count = tag.linkCount.toInt(),
                                            isGlobal = tag.isGlobal == 1L,
                                            profileIds = pIds,
                                            profileId = pIds.firstOrNull() ?: 0L,
                                        )
                                    }
                                call.respond(HttpStatusCode.OK, response)
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error getting tags", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error getting tags: ${e.message}"),
                                )
                            }
                        }

                        post("/api/tags") {
                            try {
                                val request = call.receive<AddTagRequest>()
                                val name = request.name.trim()
                                if (name.isBlank()) {
                                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Tag name is required"))
                                    return@post
                                }

                                val isPrivate = 0L

                                val effectiveIsGlobal =
                                    request.isGlobal ?: (
                                        request.profileIds == null &&
                                            (request.profileId == null || request.profileId == 0L)
                                    )
                                val requestedProfileIds =
                                    request.profileIds ?: request.profileId?.takeIf { it > 0 }?.let { listOf(it) } ?: emptyList()

                                if (!effectiveIsGlobal) {
                                    for (pId in requestedProfileIds) {
                                        val profile = deeprQueries.getProfileById(pId).executeAsOneOrNull()
                                        if (profile == null) {
                                            call.respond(
                                                HttpStatusCode.BadRequest,
                                                ErrorResponse("Profile not found: $pId"),
                                            )
                                            return@post
                                        }
                                        if (profile.isPrivate == 1L) {
                                            call.respond(
                                                HttpStatusCode.Forbidden,
                                                ErrorResponse("Private profiles are not accessible from the web interface."),
                                            )
                                            return@post
                                        }
                                    }
                                }

                                deeprQueries.transaction {
                                    deeprQueries.insertTag(name, isPrivate, if (effectiveIsGlobal) 1L else 0L)
                                    val tag = deeprQueries.getTagByName(name, isPrivate).executeAsOne()
                                    if (!effectiveIsGlobal) {
                                        requestedProfileIds.forEach { pId ->
                                            deeprQueries.insertTagProfile(tag.id, pId)
                                        }
                                    }
                                }
                                val tag = deeprQueries.getTagByName(name, isPrivate).executeAsOne()
                                call.respond(
                                    HttpStatusCode.Created,
                                    TagResponse(
                                        id = tag.id,
                                        name = tag.name,
                                        count = 0,
                                        isGlobal = effectiveIsGlobal,
                                        profileIds = requestedProfileIds,
                                        profileId = requestedProfileIds.firstOrNull() ?: 0L,
                                    ),
                                )
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error creating tag", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error creating tag: ${e.message}"),
                                )
                            }
                        }

                        put("/api/tags/{id}") {
                            try {
                                val id = call.parameters["id"]?.toLongOrNull()
                                if (id == null) {
                                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Invalid tag ID"))
                                    return@put
                                }

                                val targetTag = deeprQueries.getTagById(id).executeAsOneOrNull()
                                if (targetTag == null) {
                                    call.respond(HttpStatusCode.NotFound, ErrorResponse("Tag not found"))
                                    return@put
                                }

                                if (targetTag.isPrivate == 1L) {
                                    call.respond(
                                        HttpStatusCode.Forbidden,
                                        ErrorResponse("Private tags are not accessible from the web interface."),
                                    )
                                    return@put
                                }

                                val request = call.receive<UpdateTagRequest>()
                                val newName = request.name?.trim()?.takeIf { it.isNotBlank() } ?: targetTag.name

                                val effectiveIsGlobal =
                                    request.isGlobal ?: (
                                        if (request.profileIds != null || request.profileId != null) {
                                            request.profileIds == null && (request.profileId == null || request.profileId == 0L)
                                        } else {
                                            targetTag.isGlobal == 1L
                                        }
                                    )

                                val requestedProfileIds =
                                    if (effectiveIsGlobal) {
                                        emptyList()
                                    } else {
                                        request.profileIds ?: request.profileId?.takeIf { it > 0 }?.let { listOf(it) }
                                            ?: deeprQueries.getProfilesForTag(id).executeAsList()
                                    }

                                for (pId in requestedProfileIds) {
                                    val profile = deeprQueries.getProfileById(pId).executeAsOneOrNull()
                                    if (profile == null) {
                                        call.respond(
                                            HttpStatusCode.BadRequest,
                                            ErrorResponse("Profile not found: $pId"),
                                        )
                                        return@put
                                    }
                                    if (profile.isPrivate == 1L) {
                                        call.respond(
                                            HttpStatusCode.Forbidden,
                                            ErrorResponse("Private profiles are not accessible from the web interface."),
                                        )
                                        return@put
                                    }
                                }

                                deeprQueries.transaction {
                                    deeprQueries.updateTag(newName, if (effectiveIsGlobal) 1L else 0L, id)
                                    deeprQueries.deleteTagProfiles(id)
                                    if (!effectiveIsGlobal) {
                                        requestedProfileIds.forEach { pId ->
                                            deeprQueries.insertTagProfile(id, pId)
                                        }
                                    }
                                }
                                notifyCalDavChanged()

                                val updatedTag = deeprQueries.getTagById(id).executeAsOne()
                                val actualProfiles = deeprQueries.getProfilesForTag(id).executeAsList()
                                call.respond(
                                    HttpStatusCode.OK,
                                    TagResponse(
                                        id = updatedTag.id,
                                        name = updatedTag.name,
                                        count = 0,
                                        isGlobal = updatedTag.isGlobal == 1L,
                                        profileIds = actualProfiles,
                                        profileId = actualProfiles.firstOrNull() ?: 0L,
                                    ),
                                )
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error updating tag", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error updating tag: ${e.message}"),
                                )
                            }
                        }

                        delete("/api/tags/{id}") {
                            try {
                                val id = call.parameters["id"]?.toLongOrNull()
                                if (id == null) {
                                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Invalid tag ID"))
                                    return@delete
                                }

                                val targetTag = deeprQueries.getTagById(id).executeAsOneOrNull()
                                if (targetTag != null && targetTag.isPrivate == 1L) {
                                    call.respond(
                                        HttpStatusCode.Forbidden,
                                        ErrorResponse("Private tags are not accessible from the web interface."),
                                    )
                                    return@delete
                                }

                                deeprQueries.transaction {
                                    deeprQueries.deleteTag(id)
                                    deeprQueries.deleteTagRelations(id)
                                }
                                notifyCalDavChanged()
                                call.respond(HttpStatusCode.OK, SuccessResponse("Tag deleted successfully"))
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error deleting tag", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error deleting tag: ${e.message}"),
                                )
                            }
                        }

                        get("/api/link-info") {
                            try {
                                val url = call.request.queryParameters["url"]
                                if (url.isNullOrBlank()) {
                                    call.respond(
                                        HttpStatusCode.BadRequest,
                                        ErrorResponse("URL parameter is required"),
                                    )
                                    return@get
                                }

                                val result = networkRepository.getLinkInfo(url)
                                if (result.isSuccess) {
                                    val linkInfo = result.getOrNull()
                                    call.respond(
                                        HttpStatusCode.OK,
                                        LinkInfoResponse(
                                            title = linkInfo?.title,
                                            imageUrl = linkInfo?.image,
                                        ),
                                    )
                                } else {
                                    call.respond(
                                        HttpStatusCode.InternalServerError,
                                        ErrorResponse("Error fetching link info: ${result.exceptionOrNull()?.message}"),
                                    )
                                }
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error getting link info", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error getting link info: ${e.message}"),
                                )
                            }
                        }

                        post("/api/links/increment-count") {
                            try {
                                val id = call.request.queryParameters["id"]?.toLongOrNull()
                                if (id != null) {
                                    val targetLink = deeprQueries.getDeeprById(id).executeAsOneOrNull()
                                    if (targetLink != null) {
                                        val linkProfile = deeprQueries.getProfileById(targetLink.profileId).executeAsOneOrNull()
                                        if (linkProfile != null && linkProfile.isPrivate == 1L) {
                                            call.respond(
                                                HttpStatusCode.Forbidden,
                                                ErrorResponse("Private profiles are not accessible from the web interface."),
                                            )
                                            return@post
                                        }
                                    }
                                    accountViewModel.incrementOpenedCount(id)
                                    call.respond(HttpStatusCode.OK, SuccessResponse("Count incremented"))
                                } else {
                                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Invalid link ID"))
                                }
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error incrementing count", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error incrementing count: ${e.message}"),
                                )
                            }
                        }

                        post("/api/links/toggle-favourite") {
                            try {
                                val id = call.request.queryParameters["id"]?.toLongOrNull()
                                if (id != null) {
                                    val targetLink = deeprQueries.getDeeprById(id).executeAsOneOrNull()
                                    if (targetLink != null) {
                                        val linkProfile = deeprQueries.getProfileById(targetLink.profileId).executeAsOneOrNull()
                                        if (linkProfile != null && linkProfile.isPrivate == 1L) {
                                            call.respond(
                                                HttpStatusCode.Forbidden,
                                                ErrorResponse("Private profiles are not accessible from the web interface."),
                                            )
                                            return@post
                                        }
                                    }
                                    accountViewModel.toggleFavourite(id)
                                    call.respond(HttpStatusCode.OK, SuccessResponse("Favourite toggled"))
                                } else {
                                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Invalid link ID"))
                                }
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error toggling favourite", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error toggling favourite: ${e.message}"),
                                )
                            }
                        }

                        post("/api/links/reset-count") {
                            try {
                                val id = call.request.queryParameters["id"]?.toLongOrNull()
                                if (id != null) {
                                    val targetLink = deeprQueries.getDeeprById(id).executeAsOneOrNull()
                                    if (targetLink != null) {
                                        val linkProfile = deeprQueries.getProfileById(targetLink.profileId).executeAsOneOrNull()
                                        if (linkProfile != null && linkProfile.isPrivate == 1L) {
                                            call.respond(
                                                HttpStatusCode.Forbidden,
                                                ErrorResponse("Private profiles are not accessible from the web interface."),
                                            )
                                            return@post
                                        }
                                    }
                                    deeprQueries.resetOpenedCount(id)
                                    notifyCalDavChanged()
                                    call.respond(HttpStatusCode.OK, SuccessResponse("Count reset"))
                                } else {
                                    call.respond(HttpStatusCode.BadRequest, ErrorResponse("Invalid link ID"))
                                }
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error resetting count", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error resetting count: ${e.message}"),
                                )
                            }
                        }

                        get("/api/transfer/export") {
                            try {
                                val secretParam = call.request.queryParameters["secret"]
                                if (secretParam.isNullOrBlank() || secretParam != serverSecret) {
                                    call.respond(HttpStatusCode.Unauthorized, ErrorResponse("Unauthorized: Invalid secret"))
                                    return@get
                                }

                                val dbProfiles =
                                    deeprQueries.getAllProfiles().executeAsList().map {
                                        ProfileData(
                                            id = it.id,
                                            name = it.name,
                                            createdAt = it.createdAt,
                                            themeMode = it.themeMode ?: "system",
                                            colorTheme = it.colorTheme ?: "dynamic",
                                            priority = it.priority,
                                            isPrivate = it.isPrivate,
                                            isArchived = it.isArchived,
                                        )
                                    }

                                val dbLinks =
                                    deeprQueries.listDeeprAsc().executeAsList().map {
                                        LinkExportData(
                                            id = it.id,
                                            link = it.link,
                                            name = it.name,
                                            createdAt = it.createdAt,
                                            openedCount = it.openedCount,
                                            isFavourite = it.isFavourite,
                                            notes = it.notes ?: "",
                                            thumbnail = it.thumbnail ?: "",
                                            profileId = it.profileId,
                                            targetApp = it.targetApp,
                                        )
                                    }

                                val tagProfilesList = deeprQueries.getAllTagProfiles().executeAsList()
                                val tagProfilesMap = tagProfilesList.groupBy({ it.tagId }, { it.profileId })
                                val dbTags =
                                    deeprQueries.listAllTagsAsc().executeAsList().map {
                                        val pIds = tagProfilesMap[it.id] ?: emptyList()
                                        TagExportData(
                                            id = it.id,
                                            name = it.name,
                                            isPrivate = it.isPrivate,
                                            isGlobal = it.isGlobal == 1L,
                                            profileIds = pIds,
                                            profileId = pIds.firstOrNull() ?: 0L,
                                        )
                                    }

                                val dbLinkTags =
                                    deeprQueries.listAllLinkTags().executeAsList().map {
                                        LinkTagExportData(
                                            linkId = it.linkId,
                                            tagId = it.tagId,
                                        )
                                    }

                                val exportPkg =
                                    TransferExportPackage(
                                        profiles = dbProfiles,
                                        links = dbLinks,
                                        tags = dbTags,
                                        linkTags = dbLinkTags,
                                    )

                                call.respond(HttpStatusCode.OK, exportPkg)
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error exporting data for transfer", e)
                                call.respond(HttpStatusCode.InternalServerError, ErrorResponse(e.message ?: "Unknown error"))
                            }
                        }

                        get("/api/server-info") {
                            try {
                                val response =
                                    ServerInfoResponse(
                                        appVersion = BuildConfig.VERSION_NAME,
                                        endpoints =
                                            listOf(
                                                EndpointInfo(
                                                    method = "GET",
                                                    path = "/api/links",
                                                    description = "Get saved links. Optional query params: profileId (Long), global=1.",
                                                ),
                                                EndpointInfo(
                                                    method = "POST",
                                                    path = "/api/links",
                                                    description = "Add a new link.",
                                                    bodyFormat =
                                                        """
                                                        {
                                                          "link": "https://example.com",
                                                          "name": "Example Name",
                                                          "notes": "Optional notes",
                                                          "tags": [{"id": 0, "name": "tag", "profileId": 1}],
                                                          "profileId": 1,
                                                          "profileName": "Optional Profile (creates if missing)",
                                                          "isFavourite": false
                                                        }
                                                        """.trimIndent(),
                                                ),
                                                EndpointInfo(
                                                    method = "PUT",
                                                    path = "/api/links/{id}",
                                                    description = "Update an existing link.",
                                                    bodyFormat =
                                                        """
                                                        {
                                                          "link": "https://example.com",
                                                          "name": "Updated Name",
                                                          "notes": "Updated notes",
                                                          "tags": [{"id": 1, "name": "tag", "profileId": 1}],
                                                          "profileId": 1,
                                                          "profileName": "Optional Profile (creates if missing)",
                                                          "isFavourite": true
                                                        }
                                                        """.trimIndent(),
                                                ),
                                                EndpointInfo(
                                                    method = "DELETE",
                                                    path = "/api/links/{id}",
                                                    description = "Delete a link by ID.",
                                                ),
                                                EndpointInfo(
                                                    method = "GET",
                                                    path = "/api/profiles",
                                                    description = "Get all available profiles.",
                                                ),
                                                EndpointInfo(
                                                    method = "POST",
                                                    path = "/api/profiles",
                                                    description = "Create a new profile.",
                                                    bodyFormat =
                                                        """
                                                        {
                                                          "name": "New Profile Name",
                                                          "priority": 5
                                                        }
                                                        """.trimIndent(),
                                                ),
                                                EndpointInfo(
                                                    method = "PUT",
                                                    path = "/api/profiles/{id}",
                                                    description = "Update a profile's name, priority, or archive status.",
                                                    bodyFormat =
                                                        """
                                                        {
                                                          "name": "Updated Profile Name",
                                                          "priority": 1,
                                                          "isArchived": false
                                                        }
                                                        """.trimIndent(),
                                                ),
                                                EndpointInfo(
                                                    method = "DELETE",
                                                    path = "/api/profiles/{id}",
                                                    description = "Delete a profile by ID.",
                                                ),
                                                EndpointInfo(
                                                    method = "GET",
                                                    path = "/api/tags",
                                                    description =
                                                        "Get the global tags plus those bound to a profile. " +
                                                            "Optional query param: profileId (Long).",
                                                ),
                                                EndpointInfo(
                                                    method = "POST",
                                                    path = "/api/tags",
                                                    description = "Create a new tag. Supports isGlobal and profileIds list.",
                                                    bodyFormat =
                                                        """
                                                        {
                                                          "name": "tag name",
                                                          "isGlobal": false,
                                                          "profileIds": [1, 2]
                                                        }
                                                        """.trimIndent(),
                                                ),
                                                EndpointInfo(
                                                    method = "PUT",
                                                    path = "/api/tags/{id}",
                                                    description = "Update an existing tag's name and/or profile specificity.",
                                                    bodyFormat =
                                                        """
                                                        {
                                                          "name": "updated tag name",
                                                          "isGlobal": false,
                                                          "profileIds": [1, 2]
                                                        }
                                                        """.trimIndent(),
                                                ),
                                                EndpointInfo(
                                                    method = "DELETE",
                                                    path = "/api/tags/{id}",
                                                    description = "Delete a tag by ID.",
                                                ),
                                                EndpointInfo(
                                                    method = "GET",
                                                    path = "/api/link-info",
                                                    description = "Get metadata for a URL. Required query param: url (String).",
                                                ),
                                                EndpointInfo(
                                                    method = "POST",
                                                    path = "/api/links/increment-count",
                                                    description = "Increment opened count for a link. Required query param: id (Long).",
                                                ),
                                                EndpointInfo(
                                                    method = "POST",
                                                    path = "/api/links/toggle-favourite",
                                                    description = "Toggle favourite status for a link. Required query param: id (Long).",
                                                ),
                                                EndpointInfo(
                                                    method = "POST",
                                                    path = "/api/links/reset-count",
                                                    description = "Reset opened count for a link. Required query param: id (Long).",
                                                ),
                                                EndpointInfo(
                                                    method = "GET",
                                                    path = "/api/server-info",
                                                    description = "Get server information and API documentation.",
                                                ),
                                            ),
                                    )
                                call.respond(HttpStatusCode.OK, response)
                            } catch (e: Exception) {
                                Log.e("LocalServer", "Error getting server info", e)
                                call.respond(
                                    HttpStatusCode.InternalServerError,
                                    ErrorResponse("Error getting server info: ${e.message}"),
                                )
                            }
                        }
                    }
                }

            server?.start(wait = false)

            _isRunning.update { true }
            _serverUrl.update { "http://$ipAddress:$port" }
            Log.d("LocalServer", "Server started at ${serverUrl.value}")

            recordActivity()
            startInactivityMonitor()

            if (port == 9000) {
                generateQRCode(port)?.let { qrData -> _qrCodeData.update { qrData } }
            }

            analyticsManager.logEvent(
                com.yogeshpaliyal.deepr.analytics.AnalyticsEvents.START_LOCAL_SERVER,
                mapOf(com.yogeshpaliyal.deepr.analytics.AnalyticsParams.SERVER_PORT to port),
            )
        } catch (e: Exception) {
            Log.e("LocalServer", "Error starting server", e)

            inactivityJob?.cancel()
            inactivityJob = null
            try {
                server?.stop(500, 1000)
            } catch (_: Exception) {
            }
            server = null
            _isRunning.update { false }
            _serverUrl.update { null }
        } finally {
            isStarting = false
        }
    }

    private fun recordActivity() {
        lastActivityTime.set(System.currentTimeMillis())
    }

    private fun startInactivityMonitor() {
        inactivityJob?.cancel()
        inactivityJob =
            CoroutineScope(Dispatchers.IO).launch {
                while (isActive) {
                    val timeoutMinutes = _serverInactivityTimeoutMinutes.value
                    if (timeoutMinutes > 0) {
                        val elapsedMs = System.currentTimeMillis() - lastActivityTime.get()
                        val timeoutMs = timeoutMinutes * 60 * 1000L
                        if (elapsedMs >= timeoutMs) {
                            Log.d(
                                "LocalServer",
                                "Inactivity timeout of $timeoutMinutes min reached, stopping server automatically",
                            )
                            LocalServerService.stopService(context)
                            stopServer()
                            break
                        }
                        val remainingMs = timeoutMs - elapsedMs
                        delay(remainingMs.coerceIn(1000L, 10000L))
                    } else {
                        delay(10000L)
                    }
                }
            }
    }

    private fun isAuthorized(call: ApplicationCall): Boolean {
        val configuredPassword = _serverPassword.value
        if (configuredPassword.isBlank()) return true

        // 1. Check Authorization header: Bearer <password> or Basic <base64>
        val authHeader = call.request.headers["Authorization"]
        if (authHeader != null) {
            if (authHeader.startsWith("Bearer ", ignoreCase = true)) {
                val token = authHeader.substring(7).trim()
                if (token == configuredPassword) return true
            } else if (authHeader.startsWith("Basic ", ignoreCase = true)) {
                try {
                    val decoded =
                        String(
                            android.util.Base64.decode(
                                authHeader.substring(6).trim(),
                                android.util.Base64.DEFAULT,
                            ),
                        )
                    val pwd = if (decoded.contains(":")) decoded.substringAfter(":") else decoded
                    if (pwd == configuredPassword) return true
                } catch (_: Exception) {
                }
            }
        }

        // 2. Check X-Server-Password header
        val customHeader = call.request.headers["X-Server-Password"]
        if (customHeader != null && customHeader == configuredPassword) {
            return true
        }

        // 3. Check query parameters: ?password=<pwd> or ?auth=<pwd>
        val queryPwd = call.request.queryParameters["password"] ?: call.request.queryParameters["auth"]
        if (queryPwd != null && queryPwd == configuredPassword) {
            return true
        }

        return false
    }

    /**
     * Stops the embedded Ktor server.
     */
    override fun stopServer() {
        inactivityJob?.cancel()
        inactivityJob = null
        try {
            server?.stop(1000, 2000)
            Log.d("LocalServer", "Server stopped")
            analyticsManager.logEvent(com.yogeshpaliyal.deepr.analytics.AnalyticsEvents.STOP_LOCAL_SERVER)
        } catch (e: Exception) {
            Log.e("LocalServer", "Error stopping server", e)
        } finally {
            server = null
            _isRunning.update { false }
            _serverUrl.update { null }
        }
    }

    override suspend fun fetchAndImportFromSender(qrTransferInfo: QRTransferInfo): Result<Unit> {
        return withContext(Dispatchers.IO) {
            try {
                if (qrTransferInfo.secret.isNotEmpty()) {
                    val response: HttpResponse =
                        httpClient.get {
                            url {
                                protocol = URLProtocol.HTTP
                                host = qrTransferInfo.ip
                                port = qrTransferInfo.port
                                path("api/transfer/export")
                                parameters.append("secret", qrTransferInfo.secret)
                            }
                            timeout {
                                requestTimeoutMillis = 30000 // 30 seconds
                            }
                        }

                    if (response.status.isSuccess().not()) {
                        return@withContext Result.failure(
                            Exception("Failed to fetch data: ${response.status}"),
                        )
                    }

                    val exportPkg: TransferExportPackage = response.body()
                    importExportPackage(exportPkg)
                } else {
                    val response: HttpResponse =
                        httpClient.get {
                            url {
                                protocol = URLProtocol.HTTP
                                host = qrTransferInfo.ip
                                port = qrTransferInfo.port
                                path("api/links")
                            }
                            timeout {
                                requestTimeoutMillis = 30000 // 30 seconds
                            }
                        }

                    if (response.status.isSuccess().not()) {
                        return@withContext Result.failure(
                            Exception("Failed to fetch data: ${response.status}"),
                        )
                    }

                    val exportedData: List<LinkResponse> = response.body()
                    importToDatabase(exportedData)
                }

                Result.success(Unit)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    private fun importExportPackage(pkg: TransferExportPackage) {
        deeprQueries.transaction {
            val profileIdMap = mutableMapOf<Long, Long>()
            pkg.profiles.forEach { profile ->
                val existing = deeprQueries.getProfileByName(profile.name, profile.isPrivate).executeAsOneOrNull()
                if (existing != null) {
                    profileIdMap[profile.id] = existing.id
                } else {
                    deeprQueries.insertProfileAutoPriority(profile.name, profile.isPrivate)
                    val newProfile = deeprQueries.getProfileByName(profile.name, profile.isPrivate).executeAsOneOrNull()
                    if (newProfile != null) {
                        profileIdMap[profile.id] = newProfile.id
                        if (profile.isArchived == 1L) {
                            deeprQueries.updateProfileArchived(1L, newProfile.id)
                        }
                    }
                }
            }

            val tagIdMap = mutableMapOf<Long, Long>()
            pkg.tags.forEach { tag ->
                val isTagGlobal = tag.isGlobal || (tag.profileIds.isEmpty() && tag.profileId == 0L)
                val mappedProfileIds =
                    if (!isTagGlobal) {
                        val rawIds = if (tag.profileIds.isNotEmpty()) tag.profileIds else listOf(tag.profileId)
                        rawIds.mapNotNull { profileIdMap[it] }
                    } else {
                        emptyList()
                    }
                val existing = deeprQueries.getTagByName(tag.name, tag.isPrivate).executeAsOneOrNull()
                val targetTagId =
                    if (existing != null) {
                        existing.id
                    } else {
                        deeprQueries.insertTag(tag.name, tag.isPrivate, if (isTagGlobal) 1L else 0L)
                        val newTag = deeprQueries.getTagByName(tag.name, tag.isPrivate).executeAsOneOrNull()
                        newTag?.id ?: tag.id
                    }
                tagIdMap[tag.id] = targetTagId
                mappedProfileIds.forEach { pId ->
                    deeprQueries.insertTagProfile(targetTagId, pId)
                }
            }

            val linkIdMap = mutableMapOf<Long, Long>()
            pkg.links.forEach { link ->
                val existingList = deeprQueries.getDeeprByLink(link.link).executeAsList()
                if (existingList.isEmpty()) {
                    val localProfileId = profileIdMap[link.profileId] ?: 1L
                    deeprQueries.importDeepr(
                        link = link.link,
                        name = link.name,
                        openedCount = link.openedCount,
                        notes = link.notes,
                        thumbnail = link.thumbnail,
                        isFavourite = link.isFavourite,
                        createdAt = link.createdAt,
                        profileId = localProfileId,
                        targetApp = link.targetApp,
                    )
                    val newId = deeprQueries.lastInsertRowId().executeAsOne()
                    linkIdMap[link.id] = newId
                } else {
                    linkIdMap[link.id] = existingList.first().id
                }
            }

            pkg.linkTags.forEach { relation ->
                val localLinkId = linkIdMap[relation.linkId]
                val localTagId = tagIdMap[relation.tagId]
                if (localLinkId != null && localTagId != null) {
                    deeprQueries.addTagToLink(linkId = localLinkId, tagId = localTagId)
                }
            }
        }
    }

    /**
     * Imports a list of [LinkResponse] into the local database.
     * @param links The list of links to import.
     */
    private fun importToDatabase(links: List<LinkResponse>) {
        deeprQueries.transaction {
            links.forEach { deeplink ->
                if (deeprQueries.getDeeprByLink(deeplink.link).executeAsList().isEmpty()) {
                    deeprQueries.importDeepr(
                        link = deeplink.link,
                        name = deeplink.name,
                        openedCount = deeplink.openedCount,
                        notes = deeplink.notes,
                        thumbnail = deeplink.thumbnail,
                        isFavourite = deeplink.isFavourite,
                        createdAt = deeplink.createdAt,
                        profileId = 1L, // Default profile
                        targetApp = deeplink.targetApp,
                    )

                    val insertedId = deeprQueries.lastInsertRowId().executeAsOne()

                    deeplink.tags.forEach { tagName ->
                        deeprQueries.insertTag(name = tagName, isPrivate = 0L, isGlobal = 1L)
                        val tag =
                            deeprQueries
                                .getTagByName(tagName, 0L)
                                .executeAsOne()
                        deeprQueries.addTagToLink(
                            linkId = insertedId,
                            tagId = tag.id,
                        )
                    }
                }
            }
        }
    }

    /**
     * Generates a JSON string containing [QRTransferInfo] for QR code generation.
     * @param port The port the server is running on.
     * @return The JSON string or null if IP is unavailable or serialization fails.
     */
    private fun generateQRCode(port: Int): String? {
        val ipAddress = getIpAddress() ?: return null

        val qrInfo =
            QRTransferInfo(
                ip = ipAddress,
                port = port,
                appVersion = BuildConfig.VERSION_NAME,
                secret = serverSecret,
            )

        return try {
            Json.encodeToString(QRTransferInfo.serializer(), qrInfo)
        } catch (e: Exception) {
            Log.e("LocalServer", "Error generating QR code data", e)
            null
        }
    }

    /**
     * Retrieves the current IP address of the device.
     * Tries WiFi IP first, then falls back to other network interfaces.
     * @return The IP address string or null if not found.
     */
    private fun getIpAddress(): String? {
        try {
            // Enumerate active network interfaces first: this reliably resolves the IP both on
            // Wi-Fi and on mobile data, while WifiManager.connectionInfo only covers Wi-Fi and is
            // deprecated. Site-local IPv4 addresses (192.168.x.x, 10.x.x.x, 172.16-31.x.x) are
            // preferred, otherwise the first usable non-loopback IPv4 address wins.
            val interfaces = NetworkInterface.getNetworkInterfaces()
            var firstCandidate: String? = null
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    val networkInterface = interfaces.nextElement()
                    try {
                        if (!networkInterface.isUp || networkInterface.isLoopback || networkInterface.isVirtual) {
                            continue
                        }
                    } catch (_: Exception) {
                        continue
                    }
                    val addresses = networkInterface.inetAddresses
                    while (addresses.hasMoreElements()) {
                        val address = addresses.nextElement()
                        if (address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress) {
                            if (address.isSiteLocalAddress) {
                                return address.hostAddress
                            }
                            if (firstCandidate == null) {
                                firstCandidate = address.hostAddress
                            }
                        }
                    }
                }
            }
            firstCandidate?.let { return it }

            // Fallback to WiFi IP
            val wifiManager =
                context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiManager?.connectionInfo?.ipAddress?.let { ipInt ->
                if (ipInt != 0) {
                    return String.format(
                        Locale.US,
                        "%d.%d.%d.%d",
                        ipInt and 0xff,
                        ipInt shr 8 and 0xff,
                        ipInt shr 16 and 0xff,
                        ipInt shr 24 and 0xff,
                    )
                }
            }
        } catch (e: Exception) {
            Log.e("LocalServer", "Error getting IP address", e)
        }
        return null
    }
}

/**
 * Data class representing a link in API responses.
 */
@Serializable
data class LinkResponse(
    val id: Long,
    val link: String,
    val name: String,
    val createdAt: String,
    val openedCount: Long,
    val notes: String,
    val thumbnail: String,
    val isFavourite: Long,
    val targetApp: String = "",
    val profileId: Long = 1L,
    val profileName: String = "",
    val tags: List<String>,
)

/**
 * Data class representing tag information in API requests.
 */
@Serializable
data class TagData(
    val id: Long,
    val name: String,
    val isGlobal: Boolean? = null,
    val profileIds: List<Long>? = null,
    val profileId: Long? = null,
) {
    fun isTagGlobal(): Boolean = isGlobal ?: (profileIds == null && (profileId == null || profileId == 0L))

    fun resolveProfileIds(): List<Long> = profileIds ?: profileId?.takeIf { it > 0 }?.let { listOf(it) } ?: emptyList()

    /**
     * Converts this [TagData] to a [Tags] database object.
     */
    fun toDbTag() = Tags(id, name, 0L, if (isTagGlobal()) 1L else 0L)
}

/**
 * Data class representing a request to create a new tag.
 */
@Serializable
data class AddTagRequest(
    val name: String,
    val isGlobal: Boolean? = null,
    val profileIds: List<Long>? = null,
    val profileId: Long? = null,
)

/**
 * Data class representing a request to update an existing tag.
 */
@Serializable
data class UpdateTagRequest(
    val name: String? = null,
    val isGlobal: Boolean? = null,
    val profileIds: List<Long>? = null,
    val profileId: Long? = null,
)

/**
 * Data class representing a request to add a new link.
 */
@Serializable
data class AddLinkRequest(
    val link: String,
    val name: String,
    val notes: String = "",
    val tags: List<TagData> = emptyList(),
    val tagNames: List<String>? = null,
    val profileId: Long = 1L,
    val profileName: String? = null,
    val isFavourite: Boolean = false,
    val targetApp: String = "",
)

/**
 * Data class representing a profile in API responses.
 */
@Serializable
data class ProfileResponse(
    val id: Long,
    val name: String,
    val createdAt: String,
    val priority: Long = 0L,
    val isArchived: Long = 0L,
)

/**
 * Data class representing a request to add a new profile.
 */
@Serializable
data class AddProfileRequest(
    val name: String,
    val priority: Long? = null,
    val isArchived: Boolean? = null,
)

/**
 * Data class representing a request to update an existing profile.
 */
@Serializable
data class UpdateProfileRequest(
    val name: String? = null,
    val priority: Long? = null,
    val isArchived: Boolean? = null,
)

/**
 * Data class representing link metadata (title and thumbnail).
 */
@Serializable
data class LinkInfoResponse(
    val title: String?,
    val imageUrl: String?,
)

/**
 * Data class representing a successful API operation.
 */
@Serializable
data class SuccessResponse(
    val message: String,
)

/**
 * Data class representing an API error.
 */
@Serializable
data class ErrorResponse(
    val error: String,
)

/**
 * Data class representing a tag and its link count in API responses.
 */
@Serializable
data class TagResponse(
    val id: Long,
    val name: String,
    val count: Int,
    val isGlobal: Boolean = true,
    val profileIds: List<Long> = emptyList(),
    val profileId: Long = 0L,
)

/**
 * Data class containing connection details for transferring data between devices via QR code.
 */
@Serializable
data class QRTransferInfo(
    val ip: String,
    val port: Int,
    val appVersion: String,
    val secret: String = "",
)

@Serializable
data class TransferExportPackage(
    val profiles: List<ProfileData>,
    val links: List<LinkExportData>,
    val tags: List<TagExportData>,
    val linkTags: List<LinkTagExportData>,
)

@Serializable
data class ProfileData(
    val id: Long,
    val name: String,
    val createdAt: String,
    val themeMode: String,
    val colorTheme: String,
    val priority: Long,
    val isPrivate: Long,
    val isArchived: Long = 0L,
)

@Serializable
data class LinkExportData(
    val id: Long,
    val link: String,
    val name: String,
    val createdAt: String,
    val openedCount: Long,
    val isFavourite: Long,
    val notes: String,
    val thumbnail: String,
    val profileId: Long,
    val targetApp: String = "",
)

@Serializable
data class TagExportData(
    val id: Long,
    val name: String,
    val isPrivate: Long,
    val isGlobal: Boolean = true,
    val profileIds: List<Long> = emptyList(),
    val profileId: Long = 0L,
)

@Serializable
data class LinkTagExportData(
    val linkId: Long,
    val tagId: Long,
)

/**
 * Data class representing endpoint details in ServerInfoResponse.
 */
@Serializable
data class EndpointInfo(
    val method: String,
    val path: String,
    val description: String,
    val bodyFormat: String? = null,
)

/**
 * Data class representing the response for the server-info API.
 */
@Serializable
data class ServerInfoResponse(
    val appName: String = "Deepr",
    val appVersion: String,
    val status: String = "running",
    val endpoints: List<EndpointInfo>,
)

@Serializable
data class LoginRequest(
    val password: String = "",
)

@Serializable
data class AuthStatusResponse(
    val requiresPassword: Boolean,
    val authenticated: Boolean,
)

@Serializable
data class AuthLoginResponse(
    val success: Boolean,
    val message: String? = null,
    val error: String? = null,
)
