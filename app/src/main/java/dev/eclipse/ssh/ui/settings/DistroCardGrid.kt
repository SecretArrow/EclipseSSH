package dev.eclipse.ssh.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.eclipse.ssh.linux.DistroPresentation
import dev.eclipse.ssh.linux.LinuxDistro

/**
 * The distro cards the install screen shows while nothing is installed — the chooser that
 * replaced the dropdown: one card per [LinuxDistro] this device can run, the selected one
 * highlighted, a tap selects it the same way the dropdown did ([selectDistro] behind both).
 *
 * A grid rather than a list because the choice is a scan of equals: every card carries the same
 * three lines (name, family tag, one-line kind), so a two-column walk of them reads faster than
 * a one-column scroll of the same rows — the same shape a file explorer's grid mode takes for
 * the same reason.
 *
 * The cards are the control rather than a button inside them: a tap anywhere on the card
 * selects, so the whole card is one target for one decision — the rule the preinstall rows
 * follow with their `toggleable`, drawn here as a Card's own click.
 */
@Composable
fun DistroCardGrid(
    distros: List<LinuxDistro>,
    selected: LinuxDistro,
    onSelect: (LinuxDistro) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 160.dp),
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(distros, key = { it.id }) { distro ->
            val isSelected = distro.id == selected.id
            Card(
                onClick = { onSelect(distro) },
                shape = RoundedCornerShape(12.dp),
                colors =
                    if (isSelected) {
                        CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                    } else {
                        CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                    },
                modifier =
                    Modifier.semantics {
                        contentDescription = "Distribution ${distro.displayName}, ${DistroPresentation.cardFacts(distro)}"
                    },
            ) {
                Column(Modifier.padding(12.dp)) {
                    Text(
                        distro.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        DistroPresentation.familyTag(distro),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                    Text(
                        DistroPresentation.tagline(distro),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    DistroPresentation.downloadSizeLabel(distro)?.let { size ->
                        Text(
                            size,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}
