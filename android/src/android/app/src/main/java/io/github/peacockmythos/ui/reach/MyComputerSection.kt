package io.github.peacockmythos.ui.reach

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openminis.app.laptop.LaptopAddress
import com.openminis.app.laptop.LaptopBridgeStore
import com.openminis.app.ui.components.openExternalUrl
import io.github.peacockmythos.ui.home.MuseTones
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * «كمبيوتري»: اشتغل على كمبيوترك انت من التطبيق.
 *
 * الدخول بجوجل أو بفيسبوك، والاتنين بيوصلوا لنفس حساب بيكوك ونفس
 * كمبيوتراتك. تقدر تربط الحساب التاني من جوه حسابك عشان ما تخسرش
 * كمبيوترك لو بدّلت طريقة الدخول. الدخول للهوية بس وما بيفتحش أي
 * كمبيوتر لوحده، ومفيش باسورد جوجل أو فيسبوك في التطبيق أبدًا،
 * الدخول من الصفحة الرسمية لكل واحد. كل كمبيوتر بيتربط مرة واحدة
 * بموافقة صاحبه: رمز قصير من هنا يكتبه في رفيق بيكوك على
 * كمبيوتره، وبعدها التطبيق يشتغل على كمبيوتره هو بس، ويقدر يفصله
 * فورًا في أي وقت.
 */
private data class MyPc(val id: String, val name: String, val online: Boolean)
private data class DashAccount(val label: String, val name: String, val status: String)
private data class OwnerDash(
    val accounts: List<DashAccount> = emptyList(),
    val providers: List<Pair<String, Boolean>> = emptyList(),
    val pendingApprovals: Int = 0,
    val scheduled: List<String> = emptyList(),
    val updateVersion: String = "",
)

private fun prefs(context: Context) =
    context.getSharedPreferences("peacock-frontend", Context.MODE_PRIVATE)

private fun sessionToken(context: Context): String =
    prefs(context).getString("peacock_session", "").orEmpty()
        .ifBlank { prefs(context).getString("facebook_session", "").orEmpty() }

private fun authToken(context: Context): String {
    val session = sessionToken(context)
    if (session.isNotBlank()) return session
    // Owner install: the paired-device token identifies the owner.
    return LaptopBridgeStore(context).current()?.token.orEmpty()
}

private fun http(
    method: String,
    route: String,
    token: String,
    body: JSONObject? = null,
    session: String = "",
): Pair<Int, JSONObject> {
    val conn = URL(LaptopAddress.FIXED + route).openConnection() as HttpURLConnection
    conn.requestMethod = method
    conn.connectTimeout = 20_000
    conn.readTimeout = 30_000
    if (token.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer $token")
    if (session.isNotBlank()) conn.setRequestProperty("X-Peacock-Session", session)
    if (body != null) {
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
    }
    val code = conn.responseCode
    val text = runCatching {
        (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
    }.getOrDefault("")
    conn.disconnect()
    return code to runCatching { JSONObject(text) }.getOrDefault(JSONObject())
}

@Composable
fun MyComputerSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var identities by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var accountName by remember {
        mutableStateOf(prefs(context).getString("peacock_account_name", "").orEmpty())
    }
    var googleReady by remember { mutableStateOf<Boolean?>(null) }
    var fbReady by remember { mutableStateOf<Boolean?>(null) }
    var confirmUnlink by remember { mutableStateOf("") }
    var isOwner by remember { mutableStateOf(false) }
    var pcs by remember { mutableStateOf<List<MyPc>>(emptyList()) }
    var linkCode by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var dash by remember { mutableStateOf<OwnerDash?>(null) }

    suspend fun refresh() {
        val token = authToken(context)
        val (code, out) = withContext(Dispatchers.IO) {
            http("GET", "/computers", token)
        }
        if (code == 200) {
            val user = out.optJSONObject("user")
            isOwner = user?.optString("id") == "owner"
            accountName = user?.optString("name").orEmpty()
            // Peacock Mythos: remember the real account name for the greeting.
            val realName = user?.optJSONArray("identities")?.let { arr ->
                (0 until arr.length()).firstNotNullOfOrNull {
                    arr.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotBlank() }
                }
            }.orEmpty()
            if (realName.isNotBlank()) {
                accountName = realName
                prefs(context).edit().putString("peacock_account_name", realName).apply()
            } else {
                // No signed-in identity: no personal name anywhere.
                accountName = ""
                prefs(context).edit().remove("peacock_account_name").apply()
            }
            val ids = user?.optJSONArray("identities")
            identities = buildList {
                if (ids != null) for (i in 0 until ids.length()) {
                    val o = ids.optJSONObject(i) ?: continue
                    add(o.optString("provider") to o.optString("name"))
                }
            }
            val arr = out.optJSONArray("computers")
            pcs = buildList {
                if (arr != null) for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        MyPc(
                            o.optString("id"),
                            o.optString("name").ifBlank { "كمبيوتري" },
                            o.optBoolean("online"),
                        ),
                    )
                }
            }
        } else {
            pcs = emptyList()
            identities = emptyList()
        }
        // Owner dashboard data (owner device only; the bridge refuses others).
        if (isOwner) {
            val (dcode, dout) = withContext(Dispatchers.IO) {
                http("GET", "/app/owner-dashboard", token)
            }
            if (dcode == 200) {
                val accs = dout.optJSONArray("accounts")
                val provs = dout.optJSONArray("providers")
                val sched = dout.optJSONArray("scheduled")
                dash = OwnerDash(
                    accounts = buildList {
                        if (accs != null) for (i in 0 until accs.length()) {
                            val o = accs.optJSONObject(i) ?: continue
                            add(DashAccount(o.optString("label"), o.optString("name"), o.optString("status_ar")))
                        }
                    },
                    providers = buildList {
                        if (provs != null) for (i in 0 until provs.length()) {
                            val o = provs.optJSONObject(i) ?: continue
                            add(o.optString("name") to o.optBoolean("enabled"))
                        }
                    },
                    pendingApprovals = dout.optInt("pending_approvals", 0),
                    scheduled = buildList {
                        if (sched != null) for (i in 0 until sched.length()) {
                            val o = sched.optJSONObject(i) ?: continue
                            add(o.optString("label") + " · " + o.optString("when"))
                        }
                    },
                    updateVersion = dout.optString("update_version"),
                )
            }
        }
    }

    fun signIn(provider: String, link: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            val (code, out) = withContext(Dispatchers.IO) {
                http(
                    "POST", "/auth/$provider/start", "",
                    JSONObject().put("purpose", if (link) "link" else "login"),
                    session = if (link) sessionToken(context) else "",
                )
            }
            busy = false
            val url = out.optString("auth_url")
            if (code == 200 && url.isNotBlank()) {
                openExternalUrl(context, url)
            } else {
                message = out.optString("detail_ar").ifBlank {
                    if (provider == "google") "تسجيل جوجل لسه مش جاهز للعامة."
                    else "تسجيل فيسبوك لسه مش جاهز للعامة."
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        val (_, g) = withContext(Dispatchers.IO) {
            http("GET", "/auth/google/status", "")
        }
        googleReady = g.optBoolean("configured", false)
        val (_, f) = withContext(Dispatchers.IO) {
            http("GET", "/auth/facebook/status", "")
        }
        fbReady = f.optBoolean("configured", false)
        message = prefs(context).getString("peacock_auth_message", "").orEmpty()
        refresh()
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MuseTones.action.copy(alpha = 0.08f),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 16.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("حساباتي", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            // Real linked accounts only: Gmail/Facebook identities from the
            // account itself; anything else shows as not linked, never invented.
            listOf("google" to "جيميل", "facebook" to "فيسبوك").forEach { (provider, label) ->
                val ident = identities.firstOrNull { it.first == provider }
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text(
                        label + if (ident != null) {
                            " · مربوط" + if (ident.second.isNotBlank()) ": " + ident.second else ""
                        } else " · مش مربوط",
                        fontSize = 14.sp,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            dash?.accounts?.forEach { acc ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text(
                        acc.label + " · " + acc.status +
                            if (acc.name.isNotBlank()) ": " + acc.name else "",
                        fontSize = 14.sp,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Text("كمبيوتري", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text(
                "اشتغل على كمبيوترك انت من التطبيق. سجّل دخولك بجوجل " +
                    "أو بفيسبوك، والاتنين بيوصلوا لنفس حساب بيكوك " +
                    "ونفس كمبيوتراتك. بعدين اربط كمبيوترك مرة واحدة " +
                    "بموافقتك. الدخول للهوية بس، وما بيفتحش أي " +
                    "كمبيوتر لوحده.",
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )

            Spacer(Modifier.height(12.dp))
            val signedIn = identities.isNotEmpty()
            if (isOwner && !signedIn) {
                Text(
                    "انت صاحب الحساب، وكمبيوتراتك مربوطة بيك أصلًا.",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = MuseTones.action,
                )
                Button(
                    onClick = { signIn("google", link = false) },
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MuseTones.action),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                ) { Text("الدخول بجيميل", maxLines = 1) }
                if (googleReady == false) {
                    Text(
                        "تسجيل جيميل لسه مش شغال للعامة؛ ناقصه خطوة إعداد واحدة من صاحب الحساب.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                Button(
                    onClick = { signIn("facebook", link = false) },
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MuseTones.action),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                ) { Text("الدخول بفيسبوك", maxLines = 1) }
                if (fbReady == false) {
                    Text(
                        "تسجيل فيسبوك لسه مش شغال للعامة؛ ناقصه خطوة إعداد واحدة من صاحب الحساب.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            } else if (signedIn) {
                Text(
                    "حساب بيكوك" + if (accountName.isNotBlank()) ": $accountName" else "",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = MuseTones.action,
                )
                identities.forEach { (provider, name) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Text(
                            (if (provider == "google") "جوجل مربوط" else "فيسبوك مربوط") +
                                if (name.isNotBlank()) ": $name" else "",
                            fontSize = 14.sp,
                            modifier = Modifier.weight(1f),
                        )
                        if (identities.size > 1) {
                            OutlinedButton(
                                onClick = {
                                    if (confirmUnlink != provider) {
                                        confirmUnlink = provider
                                        message = "دوس فصل مرة كمان للتأكيد. " +
                                            "كمبيوتراتك هتفضل زي ما هي."
                                        return@OutlinedButton
                                    }
                                    confirmUnlink = ""
                                    scope.launch {
                                        val (code, out) = withContext(Dispatchers.IO) {
                                            http(
                                                "POST", "/computers/account/unlink",
                                                authToken(context),
                                                JSONObject()
                                                    .put("provider", provider)
                                                    .put("confirm", true),
                                            )
                                        }
                                        message = out.optString("detail_ar").ifBlank {
                                            if (code == 200) "اتفضل الحساب."
                                            else "ما قدرناش نفصله، حاول تاني."
                                        }
                                        refresh()
                                    }
                                },
                                shape = RoundedCornerShape(12.dp),
                            ) { Text(if (confirmUnlink == provider) "تأكيد الفصل" else "فصل") }
                        }
                    }
                }
                // Link the other identity from inside the account, so
                // switching sign-in method never loses the computers.
                if (identities.none { it.first == "google" }) {
                    Button(
                        onClick = { signIn("google", link = true) },
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MuseTones.action),
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    ) { Text("ربط حساب جيميل بحسابي", maxLines = 1) }
                    if (googleReady == false) {
                        Text(
                            "ربط جوجل لسه مش شغال للعامة؛ ناقصه خطوة " +
                                "إعداد واحدة من صاحب الحساب.",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
                if (identities.none { it.first == "facebook" }) {
                    Button(
                        onClick = { signIn("facebook", link = true) },
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MuseTones.action),
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    ) { Text("ربط حساب فيسبوك بحسابي", maxLines = 1) }
                    if (fbReady == false) {
                        Text(
                            "ربط فيسبوك لسه مش شغال للعامة؛ ناقصه خطوة " +
                                "إعداد واحدة من صاحب الحساب.",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                }
            } else {
                Button(
                    onClick = { signIn("google", link = false) },
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MuseTones.action),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("الدخول بجيميل", maxLines = 1) }
                if (googleReady == false) {
                    Text(
                        "تسجيل جيميل لسه مش شغال للعامة؛ ناقصه خطوة " +
                            "إعداد واحدة من صاحب الحساب.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                Button(
                    onClick = { signIn("facebook", link = false) },
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = MuseTones.action),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                ) { Text("الدخول بفيسبوك", maxLines = 1) }
                if (fbReady == false) {
                    Text(
                        "تسجيل فيسبوك لسه مش شغال للعامة؛ ناقصه خطوة " +
                            "إعداد واحدة من صاحب الحساب.",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                Text(
                    "الاتنين بيوصلوا لنفس حساب بيكوك. ولو دخلت بواحد، " +
                        "تقدر تربط التاني من جوه حسابك عشان كمبيوترك " +
                        "يفضل معاك مهما بدّلت طريقة الدخول.",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            Spacer(Modifier.height(12.dp))
            pcs.forEach { pc ->
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(pc.name, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text(
                            if (pc.online) "متصل · جاهز" else "مش متصل دلوقتي",
                            fontSize = 13.sp,
                            color = if (pc.online) MuseTones.action
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                val (code, out) = withContext(Dispatchers.IO) {
                                    http(
                                        "POST", "/computers/revoke",
                                        authToken(context),
                                        JSONObject().put("computer_id", pc.id),
                                    )
                                }
                                message = out.optString("detail_ar")
                                    .ifBlank { if (code == 200) "اتفضل الكمبيوتر فورًا." else "ما قدرناش نفصله، حاول تاني." }
                                refresh()
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                    ) { Text("فصل") }
                }
            }
            if (pcs.isEmpty()) {
                Text(
                    "لسه مفيش كمبيوتر مربوط بحسابك.",
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(Modifier.height(12.dp))
            Button(
                onClick = {
                    if (busy) return@Button
                    busy = true
                    scope.launch {
                        val (code, out) = withContext(Dispatchers.IO) {
                            http("POST", "/computers/link-code", authToken(context), JSONObject())
                        }
                        busy = false
                        if (code == 200) {
                            linkCode = out.optString("code")
                            message = out.optString("detail_ar")
                        } else {
                            message = out.optString("detail_ar")
                                .ifBlank { "سجّل دخولك الأول." }
                        }
                    }
                },
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MuseTones.action),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("ربط كمبيوتر", maxLines = 1) }

            if (linkCode.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    "اكتب الرمز ده في رفيق بيكوك على كمبيوترك، مرة واحدة:",
                    fontSize = 14.sp,
                )
                SelectionContainer {
                    Text(
                        linkCode,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                Text(
                    "الرمز صالح ١٠ دقائق ولمرة واحدة. بعد الربط، " +
                        "التطبيق هيشتغل على كمبيوترك انت بس.",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
                Spacer(Modifier.width(0.dp))
                OutlinedButton(
                    onClick = { scope.launch { refresh() } },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.padding(top = 8.dp),
                ) { Text("تحديث الحالة") }
            }

            if (isOwner) {
                Spacer(Modifier.height(16.dp))
                Text("لوحة المالك", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                val d = dash
                if (d == null) {
                    Text(
                        "جاري تحميل بيانات اللوحة…",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                } else {
                    Text(
                        "المزودون المجانيون: " +
                            if (d.providers.isEmpty()) "لا بيانات"
                            else d.providers.joinToString("، ") {
                                it.first + if (it.second) " شغال" else " واقف"
                            },
                        fontSize = 13.sp, lineHeight = 18.sp,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    Text(
                        "موافقات معلقة: " + d.pendingApprovals,
                        fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp),
                    )
                    Text(
                        "مهام مجدولة شغالة: " +
                            if (d.scheduled.isEmpty()) "لا شيء" else d.scheduled.joinToString("؛ "),
                        fontSize = 13.sp, lineHeight = 18.sp,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    Text(
                        "آخر نسخة منشورة: " + d.updateVersion.ifBlank { "غير معروفة" },
                        fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp),
                    )
                    OutlinedButton(
                        onClick = { scope.launch { refresh() } },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.padding(top = 8.dp),
                    ) { Text("تحديث اللوحة") }
                }
            }

            if (message.isNotBlank()) {
                Text(
                    message,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
        }
    }
}
