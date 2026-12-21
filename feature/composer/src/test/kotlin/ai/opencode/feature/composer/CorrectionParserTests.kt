package ai.opencode.feature.composer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CorrectionParserTests {
    @Test fun emptyTranscriptIsEmpty() {
        assertEquals(CorrectionCommand.Empty, CorrectionParser.parse(""))
        assertEquals(CorrectionCommand.Empty, CorrectionParser.parse("   \n\t "))
    }

    @Test fun replacePrefixesAcceptSpanishItalianAndEnglish() {
        val cases = mapOf(
            "no, dije BUM" to "BUM",
            "no dije BUM" to "BUM",
            "perdón, era BUM" to "BUM",
            "perdón era BUM" to "BUM",
            "perdona, era BUM" to "BUM",
            "perdón, dije BUM" to "BUM",
            "no, era BUM" to "BUM",
            "no, ho detto BUM" to "BUM",
            "scusa, era BUM" to "BUM",
            "no, i said BUM" to "BUM",
            "sorry, it was BUM" to "BUM",
            "no, it was BUM" to "BUM",
            "no, i meant BUM" to "BUM",
        )
        for ((raw, expected) in cases) {
            assertEquals(raw, CorrectionCommand.Replace(expected), CorrectionParser.parse(raw))
        }
    }

    @Test fun replacePrefixesIgnoreCaseAndAccentsAndKeepArgumentText() {
        assertEquals(CorrectionCommand.Replace("BUM"), CorrectionParser.parse("NO, DIJE BUM"))
        assertEquals(CorrectionCommand.Replace("Bún"), CorrectionParser.parse("Perdon era Bún"))
        assertEquals(CorrectionCommand.Replace("BUM!"), CorrectionParser.parse("PERDÓN, ERA BUM!"))
        assertEquals(CorrectionCommand.Replace("mi BUM"), CorrectionParser.parse("no, dije   mi   BUM"))
        assertEquals(CorrectionCommand.Replace("a b"), CorrectionParser.parse("  No, i said a b  "))
    }

    @Test fun replacePrefixWithoutArgumentIsAmbiguous() {
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no, dije"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no, dije   "))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("perdón, era"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("sorry, it was"))
    }

    @Test fun undoPhrasesIgnoreTrailingPunctuation() {
        val cases = listOf(
            "deshaz",
            "Deshaz!",
            "deshaz eso.",
            "deshacer",
            "Annúlla",
            "undo",
            "Undo that!",
            "¡deshaz!",
        )
        for (raw in cases) {
            assertEquals(raw, CorrectionCommand.Undo, CorrectionParser.parse(raw))
        }
    }

    @Test fun literalKeepsTextAndCollapsesSpaces() {
        assertEquals(CorrectionCommand.Literal("hola mundo"), CorrectionParser.parse("hola mundo"))
        assertEquals(CorrectionCommand.Literal("hola mundo"), CorrectionParser.parse("  hola   mundo  "))
        assertEquals(CorrectionCommand.Literal("no, dijiste BUM"), CorrectionParser.parse("no, dijiste BUM"))
        assertEquals(CorrectionCommand.Literal("deshazlo"), CorrectionParser.parse("deshazlo"))
    }

    @Test fun changeCommandsAcceptEveryLanguage() {
        assertEquals(CorrectionCommand.Change("BUM", "BUN"), CorrectionParser.parse("cambia BUM por BUN"))
        assertEquals(CorrectionCommand.Change("BUM", "BUN"), CorrectionParser.parse("cambia BUM con BUN"))
        assertEquals(CorrectionCommand.Change("BUM", "BUN"), CorrectionParser.parse("sostituisci BUM con BUN"))
        assertEquals(CorrectionCommand.Change("BUM", "BUN"), CorrectionParser.parse("change BUM for BUN"))
        assertEquals(CorrectionCommand.Change("BUM", "BUN"), CorrectionParser.parse("replace BUM with BUN"))
        assertEquals(CorrectionCommand.Change("the cat", "the dog"), CorrectionParser.parse("change the cat for the dog"))
        assertEquals(CorrectionCommand.Change("BÚN", "BUM"), CorrectionParser.parse("CAMBIA BÚN POR BUM"))
    }

    @Test fun changeCommandWithEmptyArgumentIsAmbiguous() {
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("cambia por BUN"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("cambia BUM por"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("sostituisci con BUN"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("replace with BUN"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("change BUM for"))
    }

    @Test fun changeCommandWithAnotherDelimiterInTheRestIsAmbiguous() {
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("cambia BUM por BUN por BIS"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("cambia BUM por BUN con BIS"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("change BUM for BUN with BIS"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("replace BUM with BUN for BIS"))
    }

    @Test fun changeWithoutDelimiterIsLiteral() {
        assertEquals(CorrectionCommand.Literal("cambia BUM"), CorrectionParser.parse("cambia BUM"))
        assertEquals(CorrectionCommand.Literal("change BUM"), CorrectionParser.parse("change BUM"))
    }

    @Test fun normalizeStripsAccentsAndCase() {
        assertEquals("perdon, era", CorrectionParser.normalize("Perdón, ERA"))
        assertEquals("bun", CorrectionParser.normalizeToken("¡Bún!"))
        assertTrue(CorrectionParser.normalize("SOStituisci").startsWith("sostituisci"))
    }
}
