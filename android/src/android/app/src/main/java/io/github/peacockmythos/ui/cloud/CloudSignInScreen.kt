package io.github.peacockmythos.ui.cloud

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import io.github.peacockmythos.ui.muse.MuseTopAppBar
import io.github.peacockmythos.ui.home.MuseTones
import io.github.peacockmythos.ui.reach.MyComputerSection

const val ROUTE_CLOUD_SIGN_IN = "peacock_mythos/cloud/sign-in"
const val ROUTE_CLOUD_ACCOUNT = "peacock_mythos/cloud/account"

/** Peacock Mythos: sign-in is Gmail or Facebook only, on their official pages, and it is
 * optional — the chat works without it. No email/password/code form exists in the app. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloudSignInScreen(onBack: () -> Unit, onSignedIn: () -> Unit = {}) {
    Scaffold(
        containerColor = MuseTones.canvas,
        topBar = {
            MuseTopAppBar(
                title = { Text("تسجيل الدخول") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.settings_back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()),
        ) {
            Text(
                "المحادثة شغالة من غير تسجيل دخول. الدخول بجيميل أو بفيسبوك لربط حسابك وكمبيوترك بس، وبيتم على الصفحة الرسمية.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
            )
            MyComputerSection()
            Spacer(Modifier.height(24.dp))
        }
    }
}
