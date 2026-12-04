package com.mrj.fancyai.ui.aura

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mrj.fancyai.R
import com.mrj.fancyai.ui.kit.PostInput
import com.mrj.fancyai.ui.theme.Accent
import com.mrj.fancyai.ui.theme.AccentSoft

@Composable
internal fun AuraController.AuraNanoGptPage(
    engineSelectionEnabled: Boolean,
    onActivate: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(Unit) { refreshNanoGptImageModels() }
    val shown = state.nanogptModels.filter { model ->
        query.isBlank() || model.name.contains(query, ignoreCase = true) || model.id.contains(query, ignoreCase = true)
    }
    Column(Modifier.fillMaxSize()) {
        OutlinedButton(
            onClick = onActivate,
            enabled = engineSelectionEnabled,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        ) { Text(stringResource(if (state.engine == AuraEngine.NANOGPT) R.string.cloud_active else R.string.aura_use_backend)) }
        PostInput(
            value = query,
            onValueChange = { query = it },
            hint = stringResource(R.string.cloud_search_models),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        )
        state.nanogptModelsError?.let { error ->
            Text(
                error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        if (state.nanogptModelsLoading) {
            Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Accent, strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
            }
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(shown, key = NanoGptImageModel::id) { model ->
                val selected = state.nanogptImageModel == model.id
                Row(
                    Modifier.fillMaxWidth().clickable(role = Role.Button) { selectNanoGptImageModel(model.id) }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                model.name.ifBlank { model.id },
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                fontWeight = if (selected) FontWeight.Bold else null,
                            )
                            if (model.nsfw) {
                                Text(
                                    "NSFW",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = AccentSoft,
                                )
                            }
                        }
                        Text(
                            model.id,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                        if (model.pricingSummary.isNotBlank()) {
                            Text(
                                model.pricingSummary,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                    if (selected) Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = Accent, modifier = Modifier.size(22.dp))
                }
            }
        }
    }
}
