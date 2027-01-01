package com.github.catatafishen.agentbridge.ui.markdown

import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.flavours.commonmark.CommonMarkMarkerProcessor
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.flavours.gfm.StrikeThroughDelimiterParser
import org.intellij.markdown.flavours.gfm.table.GitHubTableMarkerProvider
import org.intellij.markdown.parser.MarkerProcessor
import org.intellij.markdown.parser.MarkerProcessorFactory
import org.intellij.markdown.parser.ProductionHolder
import org.intellij.markdown.parser.constraints.CommonMarkdownConstraints
import org.intellij.markdown.parser.markerblocks.MarkerBlockProvider
import org.intellij.markdown.parser.markerblocks.providers.HtmlBlockProvider
import org.intellij.markdown.parser.markerblocks.providers.SetextHeaderProvider
import org.intellij.markdown.parser.sequentialparsers.EmphasisLikeParser
import org.intellij.markdown.parser.sequentialparsers.SequentialParser
import org.intellij.markdown.parser.sequentialparsers.SequentialParserManager
import org.intellij.markdown.parser.sequentialparsers.impl.AutolinkParser
import org.intellij.markdown.parser.sequentialparsers.impl.BacktickParser
import org.intellij.markdown.parser.sequentialparsers.impl.EmphStrongDelimiterParser
import org.intellij.markdown.parser.sequentialparsers.impl.ImageParser
import org.intellij.markdown.parser.sequentialparsers.impl.InlineLinkParser
import org.intellij.markdown.parser.sequentialparsers.impl.ReferenceLinkParser

/**
 * GitHub's Markdown as agents write it in a chat:
 * - HTML is shown as text, so Markdown inside it still counts.
 * - `---` under a line of text is a rule, not the underline of a heading.
 * - Dollar signs are text, not formulas: `$HOME`, `$5`.
 */
internal object ChatMarkdownFlavour : GFMFlavourDescriptor() {

    override val markerProcessorFactory: MarkerProcessorFactory = object : MarkerProcessorFactory {
        override fun createMarkerProcessor(productionHolder: ProductionHolder): MarkerProcessor<*> =
            BlockProcessor(productionHolder)
    }

    override val sequentialParserManager: SequentialParserManager = object : SequentialParserManager() {
        override fun getParserSequence(): List<SequentialParser> = listOf(
            AutolinkParser(listOf(MarkdownTokenTypes.AUTOLINK, GFMTokenTypes.GFM_AUTOLINK)),
            BacktickParser(),
            ImageParser(),
            InlineLinkParser(),
            ReferenceLinkParser(),
            EmphasisLikeParser(EmphStrongDelimiterParser(), StrikeThroughDelimiterParser())
        )
    }

    private class BlockProcessor(productionHolder: ProductionHolder) :
        CommonMarkMarkerProcessor(productionHolder, CommonMarkdownConstraints.BASE) {

        private val providers = super.getMarkerBlockProviders()
            .filterNot { it is HtmlBlockProvider || it is SetextHeaderProvider } + GitHubTableMarkerProvider()

        override fun getMarkerBlockProviders(): List<MarkerBlockProvider<StateInfo>> = providers
    }
}
