package com.revellc.reve

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.*
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.revellc.reconstruct.*
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

private val surveyFields =
    linkedMapOf(
        "name" to "Name",
        "type" to "Property type",
        "address" to "Address",
        "location" to "Location",
        "floors" to "Floors",
        "rooms" to "Rooms and dimensions",
        "bedrooms" to "Bedrooms",
        "bathrooms" to "Bathrooms",
        "connections" to "Connections",
        "amenities" to "Amenities",
        "exterior" to "Exterior",
        "notes" to "Notes",
    )

private fun JSONObject.labels(key: String) =
    getJSONArray(key).let { a -> List(a.length(), a::getString) }

private fun visitTime(raw: String) =
    if (raw.isBlank()) ""
    else
        apiInstant(raw)
            .atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))

@Composable
internal fun PropertyOnboarding(model: WorkspaceModel) {
    key(model.account?.id, model.account?.role) { SurveyWorkspace(model) }
}

@Composable
private fun SurveyWorkspace(model: WorkspaceModel) {
    val account = model.account ?: return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val actor = account.id
    val admin = account.role == "manager"
    val queue = remember(actor) { SurveyQueue(context.applicationContext, actor) }
    var data by remember { mutableStateOf<JSONObject?>(null) }
    var id by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var offline by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var pending by remember(id) { mutableIntStateOf(queue.pending(id)) }
    var syncProblem by remember(id) { mutableStateOf<String?>(null) }
    var staging by remember { mutableStateOf(false) }
    var needsRefresh by remember { mutableStateOf(false) }
    val visit = data?.rows("assignments")?.find { it.getString("id") == id }
    var opened by
        remember(id, visit?.optInt("revision"), visit?.optString("model")) {
            mutableStateOf<SurveyMap?>(null)
        }
    fun perform(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = ""
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "Retry"
            } finally {
                busy = false
            }
        }
    }
    suspend fun refresh() {
        try {
            val latest = model.survey(actor, "")
            data = latest
            offline = false
            withContext(Dispatchers.IO) {
                queue.saveCache(latest)
            }
        } catch (e: ApiError) {
            if (e.status in listOf(401, 403, 404)) {
                withContext(Dispatchers.IO) { queue.clearCache() }
                data = null
            }
            throw e
        } catch (e: IOException) {
            offline = true
            if (data == null)
                data =
                    withContext(Dispatchers.IO) {
                        queue.readCache() ?: throw e
                    }
        }
    }
    fun act(action: String, payload: JSONObject = JSONObject()) {
        perform {
            val path = if (visit == null) "" else "/$id"
            val result =
                model.survey(
                    actor,
                    path,
                    payload.put("action", action).put("version", visit?.getInt("version") ?: 0),
                )
            id = result.getString("id")
            refresh()
        }
    }
    LaunchedEffect(actor) { perform { refresh() } }
    LaunchedEffect(id, visit) {
        var ticks = 0
        while (isActive) {
            val (n, problem) =
                withContext(Dispatchers.IO) { queue.pending(id) to queue.problem(id) }
            if (pending > n && id.isNotEmpty()) needsRefresh = true
            pending = n
            syncProblem = problem
            val processing =
                if (id.isBlank())
                    data?.rows("assignments")?.any {
                        it.optString("state") == "processing" ||
                            it.optString("releaseStatus") == "processing"
                    } == true
                else
                    visit?.optString("state") == "processing" ||
                        visit?.optString("releaseStatus") == "processing" ||
                        visit?.optBoolean("pending") == true
            if (
                !busy &&
                    !staging &&
                    (needsRefresh ||
                        ++ticks % 8 == 0 && (offline || processing || model.page == Page.Chat))
            ) {
                needsRefresh = false
                perform { refresh() }
            }
            delay(1000)
        }
    }
    fun back() {
        id = ""
        error = ""
        opened = null
    }
    BackHandler(enabled = id.isNotEmpty()) { if (!busy && !staging) back() }
    if (id.isNotEmpty())
        TextButton(onClick = ::back, enabled = !busy && !staging) { Text(systemLabel("Back")) }
    if (error.isNotBlank()) PhoneNotice(systemLabel(error), NoticeKind.Blocked)
    if (offline) PhoneNotice(systemLabel("Offline"), NoticeKind.Info)
    if (busy || staging) LinearProgressIndicator(Modifier.fillMaxWidth())
    OutlinedButton(
        enabled = !busy,
        onClick = {
            WorkSync.schedule(context, actor)
            perform { refresh() }
        },
    ) {
        Text(systemLabel("Refresh"))
    }
    val inbox = data ?: return
    if (id == "") {
        if (admin) {
            Button(onClick = { id = "new" }) { Text(systemLabel("Create draft")) }
            TextButton(onClick = { model.open(Page.Invitations, rememberCurrent = true) }) {
                Text(systemLabel("Invitations"))
            }
            if ("onboarding" in account.roles)
                TextButton(onClick = { model.open(Page.Models) }) {
                    Text(systemLabel("My onboarding"))
                }
        }
        val rows = inbox.rows("assignments")
        if (rows.isEmpty()) Text(systemLabel("No assignments"))
        rows.forEach { item ->
            RecordRow(
                item.getJSONObject("profile").getString("name"),
                listOf(
                        visitTime(item.optString("visit")),
                        systemLabel(item.getString("state")),
                        item.getInt("stage").toString() + "/21",
                    )
                    .filter(String::isNotBlank)
                    .joinToString(" · "),
            ) {
                id = item.getString("id")
            }
        }
        return
    }
    if (admin && (id == "new" || visit?.getString("state") == "draft")) {
        SurveySchedule(inbox, visit, !busy && !offline, ::act)
        return
    }
    if (visit == null) {
        Text(systemLabel("Record not found."))
        return
    }
    val state = visit.getString("state")
    val editable = state !in setOf("draft", "submitted", "accepted", "cancelled")
    val profile = visit.getJSONObject("profile")
    val captures = visit.rows("captures")
    val areas = visit.labels("areas")
    val sha = visit.optString("model")
    val enabled = !busy && !offline && !staging
    var note by rememberSaveable(id) { mutableStateOf("") }
    Text(profile.getString("name"), style = MaterialTheme.typography.headlineSmall)
    Text(systemLabel(state) + " · " + systemLabel("Stage") + " " + visit.getInt("stage") + "/21")
    if (visit.optString("instructions").isNotBlank()) Text(visit.getString("instructions"))
    visit.labels("findings").forEach { PhoneNotice(it, NoticeKind.Blocked) }
    visit
        .rows("history")
        .filter { it.optString("note").isNotBlank() }
        .forEach {
            Detail(
                it.getString("actor") + " · " + systemLabel(it.getString("action")),
                it.getString("note"),
            )
        }
    if (model.page != Page.Chat) {
        syncProblem?.let { PhoneNotice(systemLabel(it), NoticeKind.Blocked) }
        if (pending > 0 || visit.optBoolean("pending"))
            PhoneNotice(
                systemLabel("Sync") +
                    if (pending > 0) " · " + pending else " · " + systemLabel("Processing"),
                NoticeKind.Info,
            )
        var area by rememberSaveable(id) { mutableStateOf(areas.first()) }
        val seen = captures.map { it.getString("area") }.distinct()
        Text(
            systemLabel("Areas") +
                " " +
                seen.size +
                "/" +
                areas.size +
                " · " +
                systemLabel("Photos") +
                " " +
                captures.size
        )
        Choice(
            systemLabel("Areas"),
            area,
            areas,
            { it + " · " + captures.count { c -> c.getString("area") == it } },
        ) {
            area = it
        }
        if (editable)
            key(area) {
                val targetId = id
                val targetArea = area
                var qualityWarning by remember { mutableStateOf(false) }
                if (qualityWarning)
                    PhoneNotice(systemLabel("Check focus and lighting"), NoticeKind.Blocked)
                SurveyCamera(targetArea, !staging) { original, mode, pose, onUsable ->
                    // A background refresh may be in flight when the shutter returns.
                    // Finish the durable handoff even when the user navigates away.
                    staging = true
                    opened = null
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            val warning =
                                withContext(NonCancellable + Dispatchers.IO) {
                                    val photo = original()
                                    val poor = runCatching {
                                        photoWarning(photo)
                                    }
                                        .getOrDefault(true)
                                    queue.stage(targetId, targetArea, photo, mode, pose)
                                    poor
                                }
                            qualityWarning = warning
                            if (!warning) onUsable()
                            pending = queue.pending(targetId)
                            needsRefresh = true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: "Retry"
                        } finally {
                            staging = false
                        }
                    }
                }
            }
        var preview by remember(area, visit.getInt("revision")) { mutableStateOf<Bitmap?>(null) }
        captures
            .filter { it.getString("area") == area }
            .forEachIndexed { index, capture ->
                TextButton(
                    enabled = enabled,
                    onClick = {
                        perform {
                            preview = loadCapture(context.cacheDir, model, actor, id, capture)
                        }
                    },
                ) {
                    Text(systemLabel("Photo") + " " + (index + 1))
                }
            }
        preview?.let {
            Image(it.asImageBitmap(), area, Modifier.fillMaxWidth().heightIn(max = 250.dp))
        }
        if (sha.isNotEmpty()) {
            Text(
                systemLabel(if (visit.optBoolean("verified")) "Verified" else "Draft") + " · 3D",
                style = MaterialTheme.typography.titleMedium,
            )
            Button(
                enabled = enabled && pending == 0 && !visit.optBoolean("pending"),
                onClick = {
                    perform {
                        val file = File.createTempFile("model", ".gltf", context.cacheDir)
                        try {
                            model.surveyFile(actor, "/$id/model", file)
                            opened =
                                withContext(Dispatchers.Default) {
                                    check(file.surveyDigest() == sha)
                                    SurveyMap.decode(file.readText())
                                }
                        } finally {
                            file.delete()
                        }
                    }
                },
            ) {
                Text(systemLabel("Open") + " · 3D")
            }
            opened?.let { map ->
                key(sha) { ModelInspection(map, captures, actor, id, model) }
                if (
                    state == "verified" &&
                        visit.optBoolean("verified") &&
                        !visit.optBoolean("opened")
                ) {
                    Button(
                        enabled = enabled && pending == 0 && !visit.optBoolean("pending"),
                        onClick = { act("opened", JSONObject().put("model", sha)) },
                    ) {
                        Text(systemLabel("Confirm model"))
                    }
                }
            }
        }
        visit.labels("suggestions").forEach { Text(it) }
        var show by rememberSaveable(id) { mutableStateOf(!editable) }
        OutlinedButton(onClick = { show = !show }) { Text(systemLabel("Profile")) }
        // A capture can clear confirmation during editing. Preserve unsaved fields.
        val profileKey = surveyFields.keys.map { profile.optString(it) }
        var draft by rememberSaveable(id, profileKey) { mutableStateOf(profile.toString()) }
        LaunchedEffect(profile.optBoolean("confirmed")) {
            draft = JSONObject(draft).put("confirmed", profile.optBoolean("confirmed")).toString()
        }
        var scopeText by
            rememberSaveable(id, areas.joinToString("\n")) {
                mutableStateOf(areas.joinToString("\n"))
            }
        val form = JSONObject(draft)
        if (show) {
            surveyFields.forEach { (k, label) ->
                val value = form.optString(k)
                val old = visit.optJSONObject("current")?.optString(k)
                if (!old.isNullOrBlank() && old != value) Detail(systemLabel("Current"), old)
                if (editable)
                    OutlinedTextField(
                        value,
                        { draft = form.put(k, it).toString() },
                        Modifier.fillMaxWidth(),
                        label = { Text(systemLabel(label)) },
                    )
                else Detail(systemLabel(label), value.ifBlank { "—" })
            }
            if (editable) {
                OutlinedTextField(
                    scopeText,
                    { scopeText = it },
                    Modifier.fillMaxWidth(),
                    label = { Text(systemLabel("Areas")) },
                    minLines = 3,
                )
                SurveyToggle(systemLabel("Confirmed"), form.optBoolean("confirmed")) {
                    draft = form.put("confirmed", it).toString()
                }
                Button(
                    enabled = enabled,
                    onClick = {
                        act(
                            "save",
                            JSONObject()
                                .put("profile", form)
                                .put(
                                    "areas",
                                    JSONArray(
                                        scopeText
                                            .lines()
                                            .map { it.trim() }
                                            .filter { it.isNotBlank() }
                                    ),
                                ),
                        )
                    },
                ) {
                    Text(systemLabel("Save"))
                }
            }
        }
        val unsaved =
            scopeText != areas.joinToString("\n") ||
                surveyFields.keys.any { form.optString(it) != profile.optString(it) } ||
                form.optBoolean("confirmed") != profile.optBoolean("confirmed")
        if (editable && (unsaved || !visit.optBoolean("canSubmit"))) {
            val missing = areas.filterNot { it in seen }
            val next =
                when {
                    unsaved -> systemLabel("Save") + " · " + systemLabel("Profile")
                    missing.isNotEmpty() ->
                        systemLabel("More evidence required") + " · " + missing.joinToString()
                    pending > 0 || visit.optBoolean("pending") -> systemLabel("Sync")
                    !profile.optBoolean("confirmed") ||
                        surveyFields.keys.any {
                            it != "notes" && profile.optString(it).isBlank()
                        } -> systemLabel("Profile") + " · " + systemLabel("Confirmed")
                    !visit.optBoolean("verified") -> systemLabel(state)
                    else -> systemLabel("Confirm model")
                }
            PhoneNotice(next, NoticeKind.Info)
        }
        if (editable)
            Button(
                enabled = enabled && pending == 0 && !unsaved && visit.optBoolean("canSubmit"),
                onClick = { if (queue.pending(id) == 0) act("submit") },
            ) {
                Text(systemLabel("Finish visit"))
            }
    }
    if (state != "cancelled") {
        Field(systemLabel("Message"), note, { note = it })
        OutlinedButton(
            enabled = enabled && note.isNotBlank(),
            onClick = { act("message", JSONObject().put("note", note)) },
        ) {
            Text(systemLabel("Send message"))
        }
    }
    if (admin) {
        var decision by remember(id, state, visit.getInt("version")) { mutableStateOf("") }
        if (decision.isNotEmpty()) {
            val action =
                when (decision) {
                    "accept" -> systemLabel("Accept")
                    "activate" -> systemLabel("Activate property")
                    "cancel" -> systemLabel("Cancel")
                    else -> systemLabel("Approve") + " · " + systemLabel(decision)
                }
            AlertDialog(
                onDismissRequest = { decision = "" },
                title = { Text(action) },
                text = { Text(profile.getString("name")) },
                dismissButton = {
                    TextButton(onClick = { decision = "" }) { Text(systemLabel("Back")) }
                },
                confirmButton = {
                    Button(
                        enabled = enabled,
                        onClick = {
                            if (decision in listOf("plan", "cutaway", "walkthrough"))
                                act("approve", JSONObject().put("note", decision))
                            else act(decision)
                            decision = ""
                        },
                    ) {
                        Text(action)
                    }
                },
            )
        }
        if (editable || state == "submitted")
            TextButton(enabled = enabled, onClick = { decision = "cancel" }) {
                Text(systemLabel("Cancel") + " · " + systemLabel("Visit"))
            }
        if (editable || state == "submitted")
            OutlinedButton(
                enabled = enabled && note.isNotBlank(),
                onClick = {
                    act(if (editable) "request" else "return", JSONObject().put("note", note))
                },
            ) {
                Text(systemLabel(if (editable) "Request photo" else "Return"))
            }
        if (state == "submitted")
            Button(enabled = enabled, onClick = { decision = "accept" }) {
                Text(systemLabel("Accept"))
            }
        if (state == "accepted") {
            if (visit.optString("propertyId").isEmpty())
                Button(enabled = enabled, onClick = { decision = "activate" }) {
                    Text(systemLabel("Activate property"))
                }
            Text(systemLabel("Model release"), style = MaterialTheme.typography.titleMedium)
            visit
                .optString("releaseStatus")
                .takeIf { it.isNotBlank() }
                ?.let {
                    Detail(systemLabel("Stage") + " 22", systemLabel(it))
                }
            visit
                .optString("releaseFinding")
                .takeIf { it.isNotBlank() }
                ?.let { PhoneNotice(it, NoticeKind.Blocked) }
            listOf("plan", "cutaway", "walkthrough").forEach { target ->
                OutlinedButton(
                    enabled = enabled && target !in visit.labels("approvals"),
                    onClick = { decision = target },
                ) {
                    Text(systemLabel("Approve") + " · " + systemLabel(target))
                }
            }
        }
    }
}

@Composable
private fun SurveySchedule(
    inbox: JSONObject,
    visit: JSONObject?,
    enabled: Boolean,
    act: (String, JSONObject) -> Unit,
) {
    var name by rememberSaveable {
        mutableStateOf(visit?.getJSONObject("profile")?.getString("name").orEmpty())
    }
    var areas by rememberSaveable {
        mutableStateOf(visit?.labels("areas")?.joinToString("\n").orEmpty())
    }
    var instructions by rememberSaveable {
        mutableStateOf(visit?.optString("instructions").orEmpty())
    }
    var date by rememberSaveable { mutableStateOf(visitTime(visit?.optString("visit").orEmpty())) }
    var person by rememberSaveable { mutableStateOf("") }
    var property by rememberSaveable { mutableStateOf("") }
    val people = inbox.rows("specialists").associate { it.getString("id") to it.getString("name") }
    val properties =
        inbox.rows("properties").associate { it.getString("id") to it.getString("name") }
    val fresh = systemLabel("New property")
    val draft = systemLabel("Draft")
    if (visit == null) {
        Choice(
            systemLabel("Property"),
            property,
            listOf("") + properties.keys,
            { properties[it] ?: fresh },
        ) {
            property = it
        }
        if (property == "") Field(systemLabel("Name"), name, { name = it })
    } else Text(name)
    Choice(systemLabel("Specialist"), person, listOf("") + people.keys, { people[it] ?: draft }) {
        person = it
    }
    Field(systemLabel("Visit") + " · YYYY-MM-DD HH:MM", date, { date = it })
    val time = runCatching {
        LocalDateTime.parse(date.replace(' ', 'T'))
            .atZone(ZoneId.systemDefault())
            .toInstant()
            .toString()
    }
        .getOrNull()
    OutlinedTextField(
        areas,
        { areas = it },
        Modifier.fillMaxWidth(),
        label = { Text(systemLabel("Areas")) },
        minLines = 3,
    )
    Field(systemLabel("Instructions"), instructions, { instructions = it })
    Button(
        enabled =
            enabled &&
                (time != null || date.isBlank()) &&
                (visit == null || person != "") &&
                (property != "" || name.isNotBlank()) &&
                areas.isNotBlank(),
        onClick = {
            act(
                if (visit == null) "create" else "assign",
                JSONObject()
                    .put("specialistId", person)
                    .put("propertyId", property)
                    .put("visit", time.orEmpty())
                    .put("instructions", instructions)
                    .put("profile", JSONObject().put("name", name))
                    .put(
                        "areas",
                        JSONArray(areas.lines().map { it.trim() }.filter { it.isNotBlank() }),
                    ),
            )
        },
    ) {
        Text(systemLabel(if (visit == null) "Create" else "Assign"))
    }
}

@Composable
private fun SurveyCamera(
    area: String,
    enabled: Boolean,
    accept: (() -> File, String, String, () -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var spatial by remember { mutableStateOf(false) }
    var fallback by remember { mutableStateOf(false) }
    var denied by remember { mutableStateOf(false) }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            denied = !it
            spatial = it
        }
    if (!spatial || fallback) {
        OutlinedButton(
            enabled = enabled,
            onClick = {
                fallback = !SpatialCamera.available(context)
                if (fallback) spatial = false
                else if (
                    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                )
                    spatial = true
                else permission.launch(Manifest.permission.CAMERA)
            },
        ) {
            Text(systemLabel("Live survey"))
        }
        if (fallback) PhoneNotice(systemLabel("Guided photos"), NoticeKind.Info)
        if (denied)
            PhoneNotice(
                stringResource(R.string.ui_allow_camera_access_in_android_settings_to_continue),
                NoticeKind.Blocked,
            )
        LiveCapture("photo", area, enabled) { file -> accept({ file }, "photo", "") {} }
        return
    }
    val live = remember { LiveMap() }
    var tracking by remember { mutableStateOf(false) }
    var map by remember { mutableStateOf<SurveyMap?>(null) }
    val onUse by rememberUpdatedState(accept)
    val scope = rememberCoroutineScope()
    val computation = remember { Dispatchers.Default.limitedParallelism(1) }
    var jobs by remember { mutableIntStateOf(0) }
    var focus by remember { mutableStateOf<Coverage?>(null) }
    fun update(frame: SpatialFrame, photo: Boolean = false) {
        if (!photo && jobs > 0) return
        jobs++
        scope.launch {
            try {
                val selected = focus
                val next = withContext(computation) { live.add(frame, photo, selected) }
                if (tracking && next != null) map = next
            } finally {
                jobs--
            }
        }
    }
    val camera = remember {
        runCatching {
            SpatialCamera(
                context,
                { frame ->
                    tracking = frame.tracking
                    if (frame.tracking) update(frame)
                },
                { bytes, frame ->
                    onUse(
                        {
                            File.createTempFile("survey", ".jpg", context.cacheDir).apply {
                                writeBytes(bytes)
                            }
                        },
                        frame.mode,
                        JSONObject()
                            .put("pose", JSONArray(frame.camera.toList()))
                            .put("intrinsics", JSONArray(frame.intrinsics.toList()))
                            .put("timestampNs", frame.timestamp.toString())
                            .put("origin", frame.originId)
                            .toString(),
                        { update(frame, true) },
                    )
                },
                { fallback = true },
            )
        }
            .getOrNull()
    }
    if (camera == null) {
        LaunchedEffect(Unit) { fallback = true }
        return
    }
    DisposableEffect(camera, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME)
                runCatching { camera.onResume() }.onFailure { fallback = true }
            if (event == Lifecycle.Event.ON_PAUSE) {
                tracking = false
                camera.onPause()
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            camera.close()
        }
    }
    AndroidView(factory = { camera }, modifier = Modifier.fillMaxWidth().height(280.dp))
    if (!tracking) PhoneNotice(systemLabel("Tracking paused"), NoticeKind.Blocked)
    Button(enabled = enabled && tracking, onClick = camera::capture) {
        Text(systemLabel("Take photo"))
    }
    map?.let {
        if (tracking && it.direction.isNotBlank())
            PhoneNotice(systemLabel(it.direction), NoticeKind.Info)
        SurveyCanvas(it)
        if (it.coverage.isNotEmpty()) {
            val counts = remember(it) { it.coverage.groupingBy { c -> c }.eachCount() }
            Text(systemLabel("Draft"), style = MaterialTheme.typography.titleSmall)
            val missing = systemLabel("More evidence required")
            val secondView = systemLabel("Photo") + " · +1"
            val all = systemLabel("All")
            Choice(
                systemLabel("Areas"),
                focus,
                listOf(null, Coverage.MISSING, Coverage.RECOMMENDED),
                { state ->
                    if (state == null) all
                    else
                        (if (state == Coverage.MISSING) missing else secondView) +
                            " · " +
                            (counts[state] ?: 0)
                },
            ) { state ->
                focus = state
            }
            Text(
                stringResource(R.string.ui_captured, (counts[Coverage.CAPTURED] ?: 0).toString()),
                color = surveyColor(Coverage.CAPTURED),
            )
        }
    }
    OutlinedButton(onClick = { spatial = false }) { Text(systemLabel("Back")) }
}

@Composable
private fun SurveyCanvas(map: SurveyMap, selected: Int? = null, plan: Boolean = false) {
    var yaw by remember { mutableFloatStateOf(.4f) }
    var pitch by remember { mutableFloatStateOf(.7f) }
    var zoom by remember { mutableFloatStateOf(1f) }
    val color = MaterialTheme.colorScheme.primary
    val accent = MaterialTheme.colorScheme.error
    val colors = Coverage.entries.associateWith { surveyColor(it) }
    val label = systemLabel("Models")
    val left = systemLabel("Turn left")
    val right = systemLabel("Turn right")
    val detail = systemLabel("Details")
    val all = systemLabel("All")
    val highlight = MaterialTheme.colorScheme.onSurface
    val bounds =
        remember(map) {
            val lo = FloatArray(3) { Float.POSITIVE_INFINITY }
            val hi = FloatArray(3) { Float.NEGATIVE_INFINITY }
            for (values in listOf(map.triangles, map.points, map.cameras)) values.forEachIndexed {
                i,
                x ->
                lo[i % 3] = min(lo[i % 3], x)
                hi[i % 3] = max(hi[i % 3], x)
            }
            FloatArray(4) {
                if (it < 3) (lo[it] + hi[it]) / 2 else max(1f, (0..2).maxOf { j -> hi[j] - lo[j] })
            }
        }
    Canvas(
        Modifier.fillMaxWidth()
            .height(260.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clipToBounds()
            .semantics {
                contentDescription = label
                customActions =
                    listOf(
                        CustomAccessibilityAction(left) {
                            yaw -= .5f
                            true
                        },
                        CustomAccessibilityAction(right) {
                            yaw += .5f
                            true
                        },
                        CustomAccessibilityAction(detail) {
                            zoom = (zoom * 1.5f).coerceAtMost(8f)
                            true
                        },
                        CustomAccessibilityAction(all) {
                            zoom = 1f
                            true
                        },
                    )
            }
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, scale, _ ->
                    yaw += pan.x * .01f
                    pitch = (pitch + pan.y * .01f).coerceIn(-1.57f, 1.57f)
                    zoom = (zoom * scale).coerceIn(.5f, 8f)
                }
            }
    ) {
        val k = size.minDimension * .8f * zoom / bounds[3]
        val sy = sin(yaw)
        val cy = cos(yaw)
        val sp = if (plan) 1f else sin(pitch)
        val cp = if (plan) 0f else cos(pitch)
        fun project(a: FloatArray, i: Int): Offset {
            val x = a[i] - bounds[0]
            val y = a[i + 1] - bounds[1]
            val z = a[i + 2] - bounds[2]
            return center + Offset(k * (x * cy - z * sy), k * ((x * sy + z * cy) * sp - y * cp))
        }
        val a = map.triangles
        for (i in a.indices step 3) {
            drawLine(
                (colors[map.coverage.getOrNull(i / 9)] ?: color).copy(alpha = .7f),
                project(a, i),
                project(a, if (i % 9 == 6) i - 6 else i + 3),
            )
        }
        for (i in map.points.indices step 3) drawCircle(color, 2.dp.toPx(), project(map.points, i))
        for (i in map.cameras.indices step 3) {
            val at = project(map.cameras, i)
            val current =
                if (map.poses.isEmpty()) i == map.cameras.size - 3
                else map.poses[i / 3].photo == selected
            if (current) drawCircle(highlight, 8.dp.toPx(), at)
            drawCircle(accent, 4.dp.toPx(), at)
        }
    }
}

@Composable
private fun SurveyToggle(label: String, checked: Boolean, update: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(checked, role = Role.Checkbox, onValueChange = update),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Checkbox(checked, onCheckedChange = null)
        Text(label)
    }
}

private suspend fun loadCapture(
    cache: File,
    model: WorkspaceModel,
    actor: String,
    id: String,
    capture: JSONObject,
): Bitmap {
    val file = File.createTempFile("survey", ".jpg", cache)
    try {
        model.surveyFile(actor, "/$id/captures/" + capture.getString("id"), file)
        return withContext(Dispatchers.IO) {
            check(file.surveyDigest() == capture.getString("sha256"))
            readPhoto(file) ?: throw IOException("Could not read the photo.")
        }
    } finally {
        file.delete()
    }
}

@Composable
private fun ModelInspection(
    map: SurveyMap,
    captures: List<JSONObject>,
    actor: String,
    id: String,
    model: WorkspaceModel,
) {
    var floor by rememberSaveable { mutableStateOf<Int?>(null) }
    var room by rememberSaveable { mutableStateOf<String?>(null) }
    var cutaway by rememberSaveable { mutableStateOf(false) }
    var plan by rememberSaveable { mutableStateOf(false) }
    var photo by rememberSaveable { mutableStateOf<Int?>(null) }
    val floors = remember(map) { map.parts.map { it.floor }.distinct().sorted() }
    val rooms =
        remember(map, floor) {
            map.parts
                .filter { floor == null || it.floor == floor }
                .flatMap { it.rooms }
                .distinct()
                .sorted()
        }
    val all = systemLabel("All")
    if (floors.isNotEmpty())
        Choice(systemLabel("Floors"), floor, listOf(null) + floors, { it?.toString() ?: all }) {
            floor = it
            room = null
            photo = null
        }
    if (rooms.isNotEmpty())
        Choice(systemLabel("Rooms and dimensions"), room, listOf(null) + rooms, { it ?: all }) {
            room = it
            photo = null
        }
    SurveyToggle(systemLabel("Plan"), plan) { plan = it }
    SurveyToggle(systemLabel("Cutaway"), cutaway) { cutaway = it }
    val visible =
        remember(map, floor, room, cutaway, plan) { map.select(floor, room, cutaway || plan) }
    val views =
        remember(visible, captures.size) {
            visible.poses.map { it.photo }.filter { it in 1..captures.size }.distinct().sorted()
        }
    if (visible.triangles.isNotEmpty() || visible.cameras.isNotEmpty())
        SurveyCanvas(visible, photo, plan)
    else Text(systemLabel("Record not found."))
    if (views.isEmpty()) return
    Choice(
        systemLabel("Photo"),
        photo,
        listOf(null) + views,
        { n ->
            if (n == null) "3D" else "$n · " + captures[n - 1].getString("area")
        },
    ) {
        photo = it
    }
    val view = visible.poses.find { it.photo == photo && it.photo in views } ?: return
    val source = captures[view.photo - 1]
    key(source.getString("sha256")) {
        val cache = LocalContext.current.cacheDir
        val ink = MaterialTheme.colorScheme.primaryContainer.toArgb()
        var image by remember { mutableStateOf<Bitmap?>(null) }
        var overlay by remember { mutableStateOf<Bitmap?>(null) }
        var failed by remember { mutableStateOf(false) }
        var compare by rememberSaveable { mutableStateOf(true) }
        LaunchedEffect(actor, id, ink) {
            try {
                val original = loadCapture(cache, model, actor, id, source)
                image = original
                overlay =
                    withContext(Dispatchers.Default) {
                        val scale = minOf(1f, 640f / maxOf(original.width, original.height))
                        val w = maxOf(1, (original.width * scale).roundToInt())
                        val h = maxOf(1, (original.height * scale).roundToInt())
                        val pixels = map.project(view, w, h, ink)
                        Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            }
        }
        if (failed)
            PhoneNotice(
                stringResource(R.string.ui_photo_unavailable_refresh_to_retry),
                NoticeKind.Blocked,
            )
        if (!failed && overlay == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        image?.let { original ->
            val description =
                systemLabel("Photo") + " " + view.photo + " · " + source.getString("area")
            Box(
                Modifier.fillMaxWidth()
                    .heightIn(max = 340.dp)
                    .aspectRatio(original.width.toFloat() / original.height)
            ) {
                Image(original.asImageBitmap(), description, Modifier.matchParentSize())
                if (compare)
                    overlay?.let { Image(it.asImageBitmap(), null, Modifier.matchParentSize()) }
            }
            if (overlay != null)
                SurveyToggle(stringResource(R.string.ui_match_this_photo), compare) { compare = it }
        }
    }
}
