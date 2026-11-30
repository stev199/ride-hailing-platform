package com.ridehailing.core.map

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp

/**
 * P8-7 static help cards for the rider settings slot: the curated v1 FAQ (four
 * Q&A pairs) and the legal summary. Both are STATIC app resources - honest v1:
 * there is no server-driven content surface yet (parked), so the texts state
 * exactly what the product does today instead of promising more.
 */

/** Curated v1 FAQ: booking, cancel + fees, safety + contacts, support tickets. */
@Composable
fun FaqCard(modifier: Modifier = Modifier) {
    val questions = listOf(
        R.string.faq_q1 to R.string.faq_a1,
        R.string.faq_q2 to R.string.faq_a2,
        R.string.faq_q3 to R.string.faq_a3,
        R.string.faq_q4 to R.string.faq_a4,
    )
    Card(modifier = modifier.fillMaxWidth().padding(12.dp)) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.faq_title),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { testTag = "faq_title" },
            )
            questions.forEachIndexed { index, pair ->
                Text(
                    text = stringResource(pair.first),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { testTag = "faq_q_$index" },
                )
                Text(
                    text = stringResource(pair.second),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.semantics { testTag = "faq_a_$index" },
                )
            }
        }
    }
}

/**
 * Legal summary (static honest v1): what the self-hosted stack does with rider
 * data today, plus the explicit note that server-driven legal documents are NOT
 * built (parked) - this static text is the only legal surface in the app.
 */
@Composable
fun LegalCard(modifier: Modifier = Modifier) {
    Card(modifier = modifier.fillMaxWidth().padding(12.dp)) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.legal_title),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { testTag = "legal_title" },
            )
            Text(
                text = stringResource(R.string.legal_body),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { testTag = "legal_body" },
            )
            Text(
                text = stringResource(R.string.legal_parked_note),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.semantics { testTag = "legal_parked_note" },
            )
        }
    }
}
