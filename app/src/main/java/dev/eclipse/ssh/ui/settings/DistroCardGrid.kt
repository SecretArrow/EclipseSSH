package dev.eclipse.ssh.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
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
 * A [FlowRow] rather than a list or a lazy grid for two reasons that are the same reason: the
 * section body this composable lives in is a scrollable Column, and a vertically scrolling
 * component inside one is a crash ("measured with an infinity maximum height constraints"),
 * not a warning — while the whole catalogue for any one device is a handful of entries (five
 * Ubuntu series, a few Alpine, a few Debian-family), far too few to need windowed layout. The
 * cards wrap two to a row on a phone and wider on a tablet, and the section's own scroll
 * carries anything past the fold — the same shape the preinstall rows below take.
 *
 * The cards are the control rather than a button inside them: a tap anywhere on the card
 * selects, so the whole card is one target for one decision — the rule the preinstall rows
 * follow with their `toggleable`, drawn here as a Card's own click. The selected card also
 * says so in semantics (the highlight is colour alone otherwise, which is exactly the fact a
 * screen reader cannot see); the description states it rather than duplicating the card's own
 * text, because a Card's merged children already announce the name, tag and tagline.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DistroCardGrid(
    distros: List<LinuxDistro>,
    selected: LinuxDistro,
    onSelect: (LinuxDistro) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        distros.forEach { distro ->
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
                    Modifier
                        .width(172.dp)
                        .semantics {
                            role = Role.Button
                            if (isSelected) {
                                this.selected = true
                                contentDescription = "Selected"
                            }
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
