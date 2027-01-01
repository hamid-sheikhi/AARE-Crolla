package net.prototux.aare.carlife

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import net.prototux.aare.ui.Section

/**
 * Controls the direct Baidu CarLife Wi-Fi server inside AARE's Connection page.
 */
@Composable
fun CarLifeCard() {
    val ctx = LocalContext.current
    val status by CarLifeService.status.collectAsState()
    Section("Toyota Corolla (CarLife Wi-Fi)") {
        Text(
            text = status.label,
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Direct AARE encoder · TCP ${CarLifeService.PORT_CMD}/${CarLifeService.PORT_VIDEO}/${CarLifeService.PORT_CTRL} · UDP ${CarLifeProtocol.DISCOVERY_PORT}/${CarLifeBeacon.HELLO_PORT}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!status.running) {
                Button(onClick = { CarLifeService.start(ctx) }) {
                    Text("Start Corolla Wi-Fi")
                }
            } else {
                Button(onClick = { CarLifeService.goToCarHome() }) {
                    Text("Toyota Home")
                }
                OutlinedButton(onClick = { CarLifeService.stop(ctx) }) {
                    Text("Stop")
                }
            }
        }
    }
}
