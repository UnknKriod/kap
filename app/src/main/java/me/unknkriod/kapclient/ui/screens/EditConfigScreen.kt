package me.unknkriod.kapclient.ui.screens

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.unknkriod.kapclient.R
import me.unknkriod.kapclient.data.VpnConfig
import me.unknkriod.kapclient.ui.viewmodel.VpnViewModel

private enum class UplinkMode {
    QUERY,
    COOKIE,
    SPLIT
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditConfigScreen(
    viewModel: VpnViewModel,
    configId: Long?,
    onNavigateBack: () -> Unit
) {
    val configs by viewModel.configs.collectAsStateWithLifecycle()
    val existingConfig = remember(configId, configs) {
        configs.find { it.id == configId }
    }

    var name by remember { mutableStateOf(existingConfig?.name ?: "") }
    var server by remember { mutableStateOf(existingConfig?.server ?: "") }
    var uid by remember { mutableStateOf(existingConfig?.uid ?: "") }
    var psk by remember { mutableStateOf("") }
    
    LaunchedEffect(existingConfig) {
        existingConfig?.let {
            psk = viewModel.getPsk(it.id) ?: ""
        }
    }
    
    var behindCdn by remember { mutableStateOf(existingConfig?.behindCdn ?: false) }
    var uplinkMode by remember {
        mutableStateOf(
            when {
                existingConfig?.splitUplink == true -> UplinkMode.SPLIT
                existingConfig?.cookieUplink == true -> UplinkMode.COOKIE
                else -> UplinkMode.QUERY
            }
        )
    }
    var debug by remember { mutableStateOf(existingConfig?.debug ?: false) }
    var insecure by remember { mutableStateOf(existingConfig?.insecure ?: false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (configId == null) stringResource(R.string.add_configuration) else "Edit Config") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cancel))
                    }
                },
                actions = {
                    IconButton(onClick = {
                        val config = VpnConfig(
                            id = configId ?: 0,
                            name = name,
                            server = server,
                            uid = uid.ifBlank { null },
                            behindCdn = behindCdn,
                            debug = debug,
                            insecure = insecure,
                            cookieUplink = uplinkMode == UplinkMode.COOKIE,
                            splitUplink = uplinkMode == UplinkMode.SPLIT,
                            downlinkWorkers = existingConfig?.downlinkWorkers ?: 2,
                            uplinkPipeline = existingConfig?.uplinkPipeline ?: 8,
                            subscriptionId = existingConfig?.subscriptionId,
                            sni = existingConfig?.sni
                        )
                        viewModel.saveConfig(config, psk)
                        onNavigateBack()
                    }) {
                        Icon(Icons.Default.Save, contentDescription = "Save")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Name") },
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = server,
                onValueChange = { server = it },
                label = { Text("Server URL") },
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = uid,
                onValueChange = { uid = it },
                label = { Text("UID") },
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = psk,
                onValueChange = { psk = it },
                label = { Text("PSK") },
                modifier = Modifier.fillMaxWidth(),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
            )

            HorizontalDivider()
            Text("Advanced Settings", fontWeight = FontWeight.Bold)

            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = behindCdn, onCheckedChange = { behindCdn = it })
                Text("Behind CDN")
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(48.dp)
            ) {
                Text(
                    text = "Uplink",
                    style = MaterialTheme.typography.bodyMedium
                )

                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier
                        .height(42.dp)
                        .width(220.dp)
                ) {
                    val targetIndex = when (uplinkMode) {
                        UplinkMode.QUERY -> 0f
                        UplinkMode.COOKIE -> 1f
                        UplinkMode.SPLIT -> 2f
                    }

                    val indicatorOffset by animateFloatAsState(
                        targetValue = targetIndex,
                        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                        label = "indicatorOffset"
                    )

                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(4.dp)
                    ) {
                        val tabWidth = maxWidth / 3

                        Box(
                            modifier = Modifier
                                .offset(x = tabWidth * indicatorOffset)
                                .width(tabWidth)
                                .fillMaxHeight()
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary)
                        )

                        Row(
                            modifier = Modifier.fillMaxSize(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val modes = listOf(
                                UplinkMode.QUERY to "Query",
                                UplinkMode.COOKIE to "Cookie",
                                UplinkMode.SPLIT to "Split"
                            )

                            modes.forEach { (mode, label) ->
                                val isSelected = uplinkMode == mode
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .clickable(
                                            interactionSource = remember { MutableInteractionSource() },
                                            indication = null
                                        ) { uplinkMode = mode },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = insecure, onCheckedChange = { insecure = it })
                Column {
                    Text("Insecure (Skip TLS Verify)")
                    if (insecure) {
                        Text(
                            "Warning: Traffic may be visible to others",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = debug, onCheckedChange = { debug = it })
                Text("Debug Logging")
            }
            
            if (configId != null) {
                Spacer(modifier = Modifier.height(32.dp))
                Button(
                    onClick = {
                        existingConfig?.let { viewModel.deleteConfig(it) }
                        onNavigateBack()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) {
                    Text(stringResource(R.string.delete_config))
                }
            }
        }
    }
}
