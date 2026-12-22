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

    @Test fun replaceAllParsesUserExampleAndOptionalInterjection() {
        assertEquals(
            CorrectionCommand.ReplaceAll("BOOM", "BUN"),
            CorrectionParser.parse("oye, no es BOOM, B-O-O-M, es BOOM, B-U-N"),
        )
        assertEquals(
            CorrectionCommand.ReplaceAll("BOOM", "BUN"),
            CorrectionParser.parse("no es B-O-O-M, es BUN"),
        )
        assertEquals(
            CorrectionCommand.ReplaceAll("boom", "bun"),
            CorrectionParser.parse("oye no es boom es bun"),
        )
        assertEquals(
            CorrectionCommand.ReplaceAll("boom", "bun"),
            CorrectionParser.parse("oiga, no es boom, es bun"),
        )
    }

    @Test fun replaceAllAcceptsItalianAndEnglish() {
        assertEquals(
            CorrectionCommand.ReplaceAll("BOOM", "BUN"),
            CorrectionParser.parse("non è B-O-O-M, è B-U-N"),
        )
        assertEquals(
            CorrectionCommand.ReplaceAll("BOOM", "BUN"),
            CorrectionParser.parse("non è BOOM, era BUN"),
        )
        assertEquals(
            CorrectionCommand.ReplaceAll("BOOM", "BUN"),
            CorrectionParser.parse("no, it's not BOOM, it's BUN"),
        )
        assertEquals(
            CorrectionCommand.ReplaceAll("BOOM", "BUN"),
            CorrectionParser.parse("no, it\u2019s not BOOM, it\u2019s BUN"),
        )
    }

    @Test fun replaceAllRecognizesSpelledWordsWithHyphensSpacesAndDots() {
        assertEquals(
            CorrectionCommand.ReplaceAll("BOOM", "BUN"),
            CorrectionParser.parse("no es B-O-O-M, es B-U-N"),
        )
        assertEquals(
            CorrectionCommand.ReplaceAll("BOOM", "BUN"),
            CorrectionParser.parse("no es B O O M, es B U N"),
        )
        assertEquals(
            CorrectionCommand.ReplaceAll("BOOM", "BUN"),
            CorrectionParser.parse("no es B.O.O.M, es B.U.N"),
        )
        assertEquals(
            CorrectionCommand.ReplaceAll("boom", "bun"),
            CorrectionParser.parse("no es boom, B-O-O-M, es bun, B-U-N"),
        )
    }

    @Test fun replaceAllKeepsWordFormWhenSpellingMatches() {
        assertEquals(
            CorrectionCommand.ReplaceAll("boom", "Bun"),
            CorrectionParser.parse("no es boom, es Bun, B-U-N"),
        )
        assertEquals(
            CorrectionCommand.ReplaceAll("BOOM", "Bun"),
            CorrectionParser.parse("no es B-O-O-M, es Bun, B-U-N"),
        )
    }

    @Test fun replaceAllUsesSpelledFormWhenItDiffersFromWord() {
        assertEquals(
            CorrectionCommand.ReplaceAll("BOOM", "BUN"),
            CorrectionParser.parse("no es B-O-O-M, es BOOM, B-U-N"),
        )
        assertEquals(
            CorrectionCommand.ReplaceAll("boom", "BUN"),
            CorrectionParser.parse("no es boom, es BOOM, B-U-N"),
        )
    }

    @Test fun replaceAllWithEmptyOrConflictingArgumentsIsAmbiguous() {
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no es"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no es, es BUN"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no es BOOM, es"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no es BOOM, es BUN, es BIS"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no es BOOM BOOM, es BUN"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no es BOOM, B-O-O-X, es BUN"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no es BOOM, es bun bun"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no, it's not"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("non è"))
    }

    @Test fun replaceAllReplacementOverLengthLimitIsAmbiguous() {
        val tooLong = "x".repeat(121)
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no es BOOM, es $tooLong"))
    }

    @Test fun replacementNaturalPhrasesWithoutDelimiterAreLiteral() {
        assertEquals(CorrectionCommand.Literal("no es que sea malo"), CorrectionParser.parse("no es que sea malo"))
        assertEquals(CorrectionCommand.Literal("no es verdad"), CorrectionParser.parse("no es verdad"))
        assertEquals(CorrectionCommand.Literal("no es BOOM"), CorrectionParser.parse("no es BOOM"))
        assertEquals(CorrectionCommand.Literal("non è vero"), CorrectionParser.parse("non è vero"))
        assertEquals(CorrectionCommand.Literal("it's not working"), CorrectionParser.parse("it's not working"))
    }

    @Test fun replaceAllRejectsMixedPartialSpelling() {
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no es boom, es B-O-O M"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no es boom, es B-O-O-M X"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no es boom, es B.O.O.M X"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no es boom, es B O O M, X"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no es boom, es B-O-O, M"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no es boom, es X, B-O-O-M"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no es B-O-O M, es bun"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no es B-O-O-M X, es bun"))
        assertEquals(CorrectionCommand.Ambiguous, CorrectionParser.parse("no es B O O M, X, es bun"))
    }

    @Test fun shortHyphenatedOrDottedWordsAreNotSpellings() {
        assertEquals(CorrectionCommand.ReplaceAll("a-b", "otro"), CorrectionParser.parse("no es a-b, es otro"))
        assertEquals(CorrectionCommand.ReplaceAll("U.S", "BUN"), CorrectionParser.parse("no es U.S., es B-U-N"))
        assertEquals(CorrectionCommand.ReplaceAll("B-U", "BUN"), CorrectionParser.parse("no es B-U, es B-U-N"))
    }

    @Test fun leadingHyphenatedSpellingIsAccepted() {
        assertEquals(
            CorrectionCommand.ReplaceAll("BOOM", "BUN"),
            CorrectionParser.parse("no es -B-O-O-M, es -B-U-N"),
        )
    }

    @Test fun replaceAllDropsTrailingPunctuationFromReplacement() {
        assertEquals(CorrectionCommand.ReplaceAll("BOOM", "BUN"), CorrectionParser.parse("no es BOOM, es BUN."))
        assertEquals(CorrectionCommand.ReplaceAll("BOOM", "BUN"), CorrectionParser.parse("no es BOOM, es BUN!"))
        assertEquals(CorrectionCommand.ReplaceAll("BOOM", "BUN"), CorrectionParser.parse("no es BOOM; es BUN"))
        assertEquals(CorrectionCommand.ReplaceAll("BOOM", "BUN"), CorrectionParser.parse("no es BOOM: es BUN"))
        assertEquals(CorrectionCommand.ReplaceAll("BOOM", "BUN"), CorrectionParser.parse("no es BOOM, es: BUN"))
    }

    @Test fun existingCommandsRemainUnchanged() {
        assertEquals(CorrectionCommand.Replace("BUM"), CorrectionParser.parse("no, dije BUM"))
        assertEquals(CorrectionCommand.Replace("BUM"), CorrectionParser.parse("perdón, era BUM"))
        assertEquals(CorrectionCommand.Change("BUM", "BUN"), CorrectionParser.parse("cambia BUM por BUN"))
        assertEquals(CorrectionCommand.Undo, CorrectionParser.parse("deshaz"))
        assertEquals(CorrectionCommand.Literal("hola no es BOOM"), CorrectionParser.parse("hola no es BOOM"))
    }
}
