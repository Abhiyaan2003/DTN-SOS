package dtnsos.app.ui.screens.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dtnsos.app.R
import dtnsos.app.net.MqttPublisher
import dtnsos.app.ui.components.DtnTextField
import dtnsos.app.ui.components.GhostButton
import dtnsos.app.ui.components.PrimaryButton
import dtnsos.app.ui.components.ScreenScaffold
import dtnsos.app.ui.data.LocalMeshUiRepository
import dtnsos.app.ui.theme.DtnColors
import dtnsos.app.ui.theme.DtnType
import kotlinx.coroutines.launch

@Composable
fun GatewaySetupScreen(
    onSaveAndBecomeGateway: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val repo = LocalMeshUiRepository.current
    val scope = rememberCoroutineScope()
    val publisher = remember { MqttPublisher(context.applicationContext) }

    var sessionCode by remember { mutableStateOf(publisher.sessionCode()) }
    var brokerAddress by remember { mutableStateOf("${publisher.brokerHost()}:${publisher.brokerPort()}") }
    var accessToken by remember { mutableStateOf(publisher.sessionToken()) }
    var orsApiKey by remember {
        mutableStateOf(
            context.getSharedPreferences("dtnsos_prefs", android.content.Context.MODE_PRIVATE)
                .getString("ors_api_key", "") ?: ""
        )
    }
    var showToken by remember { mutableStateOf(false) }

    var isTesting by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }

    ScreenScaffold(modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = DtnColors.TextPrimary
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.gateway_setup_title),
                style = DtnType.headline,
                color = DtnColors.TextPrimary
            )
        }

        Text(
            text = stringResource(R.string.gateway_setup_helper),
            style = DtnType.body,
            color = DtnColors.TextSecondary
        )

        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            DtnTextField(
                value = sessionCode,
                onValueChange = { sessionCode = it.uppercase().take(12) },
                placeholder = "Session code (e.g. ABC123)"
            )

            DtnTextField(
                value = brokerAddress,
                onValueChange = { brokerAddress = it },
                placeholder = stringResource(R.string.label_broker_address),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
            )

            DtnTextField(
                value = accessToken,
                onValueChange = { accessToken = it },
                placeholder = "Session token (matches dashboard)",
                visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
            )

            DtnTextField(
                value = orsApiKey,
                onValueChange = { orsApiKey = it },
                placeholder = "OpenRouteService API key (optional; Direct mode works without it)",
                visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
            )

            GhostButton(
                text = if (showToken) "Hide token" else "Show token",
                onClick = { showToken = !showToken },
                height = 40.dp
            )
        }

        Spacer(Modifier.height(8.dp))

        if (isTesting) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.CenterHorizontally),
                color = DtnColors.Cream
            )
        } else {
            PrimaryButton(
                text = stringResource(R.string.action_test_connection),
                onClick = {
                    isTesting = true
                    testResult = null
                    scope.launch {
                        val res = publisher.testConnection(brokerAddress)
                        isTesting = false
                        testResult = res.fold(
                            onSuccess = { true to "+ Connected (TLS 8883)" },
                            onFailure = { false to (it.message ?: "Connection failed") }
                        )
                    }
                }
            )
        }

        testResult?.let { (success, text) ->
            Text(
                text = text,
                style = DtnType.bodyStrong,
                color = if (success) DtnColors.Positive else DtnColors.Negative
            )
        }

        Spacer(Modifier.height(8.dp))

        PrimaryButton(
            text = stringResource(R.string.action_save_gateway),
            onClick = {
                publisher.saveSettings(sessionCode, brokerAddress, accessToken)
                context.getSharedPreferences("dtnsos_prefs", android.content.Context.MODE_PRIVATE)
                    .edit().putString("ors_api_key", orsApiKey.trim()).apply()
                repo.refreshGatewayMqtt()
                onSaveAndBecomeGateway()
            },
            enabled = testResult?.first == true || sessionCode.isNotBlank()
        )
    }
}

