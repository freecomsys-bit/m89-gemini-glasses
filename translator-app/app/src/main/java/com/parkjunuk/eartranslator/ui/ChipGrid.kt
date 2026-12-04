package com.parkjunuk.eartranslator.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Splits [items] into the rows of an evenly weighted grid of [columns] cells.
 *
 * 1.0.6 uses it for the language chips: the five languages of one ear become 3 + 2 so that no chip
 * ever leaves the screen (the 1.0.5 flow row pushed "필리핀어" onto an awkward row of its own and
 * the interpreter tab scrolled "필리핀어" out of sight). Kept free of Compose so the split itself
 * is covered by a JVM unit test.
 */
internal fun <T> gridRows(items: List<T>, columns: Int): List<List<T>> {
    require(columns > 0) { "columns must be positive" }
    return if (items.isEmpty()) emptyList() else items.chunked(columns)
}

/**
 * A grid whose cells all share one width: each row is a [Row] of [Modifier.weight] cells, and an
 * incomplete last row is centred with half-weight gaps so its cells keep the size of the cells
 * above instead of stretching to fill the row.
 */
@Composable
internal fun <T> EvenChipGrid(
    rows: List<List<T>>,
    columns: Int,
    chip: @Composable (T, Modifier) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        rows.forEach { row ->
            val missing = columns - row.size
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (missing > 0) Spacer(Modifier.weight(missing / 2f))
                row.forEach { item -> chip(item, Modifier.weight(1f)) }
                if (missing > 0) Spacer(Modifier.weight(missing / 2f))
            }
        }
    }
}
