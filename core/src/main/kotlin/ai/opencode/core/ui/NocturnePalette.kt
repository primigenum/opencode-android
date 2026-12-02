package ai.opencode.core.ui

/**
 * Sleep-oriented minimalist plum-violet palette for [AppTheme.Nocturne].
 *
 * Dark mode rotates the violet hue to ~308-312° in OKLCH (warm plum-amethyst rather than 275-285°
 * blue-indigo), uses a deep off-black plum canvas (`#0d0812`, L=0.148), caps primary text at warm
 * lavender (`#c7bfcd`, L=0.815, APCA Lc ≈ -69.4, WCAG 11.06:1) to prevent dark-adapted halation
 * while cutting linear blue emission by ~33-50% vs Dracula/Catppuccin, and keeps [ThemeVariant.accent]
 * at a lightness where [ThemeRGBA.highContrastForeground] picks dark ink instead of glaring white.
 */
internal object NocturnePalette {
    val nocturne = ThemeDefinition(
        id = AppTheme.Nocturne,
        title = "Nocturne",
        light = ThemeVariant(
            canvas = ThemeRGBA(0.9561, 0.9453, 0.9673), /* #f4f1f7 · oklch(0.962 0.008 308deg) */
            canvasWeak = ThemeRGBA(0.9289, 0.9154, 0.9428), /* #ede9f0 · oklch(0.94 0.01 308deg) */
            codeBand = ThemeRGBA(0.9133, 0.8999, 0.9272), /* #e9e5ec · oklch(0.928 0.01 308deg) */
            userBubble = ThemeRGBA(0.8819, 0.8646, 0.8998), /* #e1dce5 · oklch(0.902 0.013 308deg) */
            surfaceStrong = ThemeRGBA(0.8367, 0.8155, 0.8584), /* #d5d0db · oklch(0.865 0.016 308deg) */
            text = ThemeRGBA(0.2097, 0.1593, 0.2548), /* #352941 · oklch(0.305 0.046 308deg) */
            bodyText = ThemeRGBA(0.2616, 0.2135, 0.3059), /* #43364e · oklch(0.3576 0.0429 308deg) */
            textStrong = ThemeRGBA(0.0715, 0.0299, 0.1054), /* #12081b · oklch(0.16 0.042 308deg) */
            textWeak = ThemeRGBA(0.3627, 0.3184, 0.405), /* #5c5167 · oklch(0.455 0.038 308deg) */
            textTertiary = ThemeRGBA(0.5487, 0.5166, 0.5808), /* #8c8494 · oklch(0.625 0.026 308deg) */
            border = ThemeRGBA(0.7986, 0.7776, 0.8202), /* #ccc6d1 · oklch(0.835 0.016 308deg) */
            borderStrong = ThemeRGBA(0.7153, 0.6869, 0.7441), /* #b6afbe · oklch(0.765 0.022 308deg) */
            accent = ThemeRGBA(0.5029, 0.2864, 0.6689), /* #8049ab · oklch(0.515 0.155 308deg) */
            link = ThemeRGBA(0.4513, 0.2139, 0.6217), /* #73379f · oklch(0.465 0.165 308deg) */
            syntaxKeyword = ThemeRGBA(0.5808, 0.2136, 0.5601), /* #94368f · oklch(0.5 0.165 330deg) */
            syntaxString = ThemeRGBA(0.1222, 0.4164, 0.1938), /* #1f6a31 · oklch(0.465 0.115 148deg) */
            syntaxNumber = ThemeRGBA(0.5909, 0.2847, 0.0965), /* #974919 · oklch(0.495 0.12 48deg) */
            syntaxComment = ThemeRGBA(0.4584, 0.4224, 0.4939), /* #756c7e · oklch(0.545 0.03 308deg) */
            syntaxType = ThemeRGBA(0.3685, 0.2755, 0.6724), /* #5e46ab · oklch(0.475 0.155 290deg) */
            diffAddedFill = ThemeRGBA(0.8013, 0.901, 0.8231), /* #cce6d2 · oklch(0.9 0.038 152deg) */
            diffRemovedFill = ThemeRGBA(0.9684, 0.8354, 0.8429), /* #f7d5d7 · oklch(0.902 0.038 14deg) */
            glassDiffAddedFill = ThemeRGBA(0.1089, 0.4887, 0.2622, 0.16), /* #1c7d43 · oklch(0.52 0.125 152deg) */
            glassDiffRemovedFill = ThemeRGBA(0.6471, 0.214, 0.2883, 0.14), /* #a5374a · oklch(0.5 0.145 14deg) */
            diffAddedText = ThemeRGBA(0.071, 0.3997, 0.2073), /* #126635 · oklch(0.45 0.11 152deg) */
            diffRemovedText = ThemeRGBA(0.6075, 0.1761, 0.2565), /* #9b2d41 · oklch(0.47 0.145 14deg) */
            swatchCanvas = ThemeRGBA(0.9561, 0.9453, 0.9673), /* #f4f1f7 · oklch(0.962 0.008 308deg) */
            swatchRing = ThemeRGBA(0.7528, 0.7399, 0.7662), /* #c0bdc3 · oklch(0.802 0.01 308deg) */
            swatchAccent = ThemeRGBA(0.5087, 0.2922, 0.6752), /* #824bac · oklch(0.52 0.155 308deg) */
        ),
        dark = ThemeVariant(
            canvas = ThemeRGBA(0.052, 0.0323, 0.0701), /* #0d0812 · oklch(0.148 0.022 308deg) */
            canvasWeak = ThemeRGBA(0.0747, 0.053, 0.0944), /* #130e18 · oklch(0.174 0.023 308deg) */
            codeBand = ThemeRGBA(0.1017, 0.0784, 0.1233), /* #1a141f · oklch(0.204 0.024 308deg) */
            userBubble = ThemeRGBA(0.1297, 0.1047, 0.1531), /* #211b27 · oklch(0.234 0.025 308deg) */
            surfaceStrong = ThemeRGBA(0.1644, 0.1376, 0.1897), /* #2a2330 · oklch(0.27 0.026 308deg) */
            text = ThemeRGBA(0.7814, 0.7478, 0.8042), /* #c7bfcd · oklch(0.815 0.022 312deg) */
            bodyText = ThemeRGBA(0.7145, 0.6818, 0.7374), /* #b6aebc · oklch(0.7617 0.022 312deg) */
            textStrong = ThemeRGBA(0.9019, 0.8799, 0.917), /* #e6e0ea · oklch(0.915 0.014 312deg) */
            textWeak = ThemeRGBA(0.5691, 0.5317, 0.6062), /* #91889b · oklch(0.64 0.03 308deg) */
            textTertiary = ThemeRGBA(0.3675, 0.3351, 0.3993), /* #5e5566 · oklch(0.465 0.028 308deg) */
            border = ThemeRGBA(0.248, 0.2219, 0.2734), /* #3f3946 · oklch(0.355 0.024 308deg) */
            borderStrong = ThemeRGBA(0.3174, 0.2881, 0.3462), /* #514958 · oklch(0.42 0.026 308deg) */
            accent = ThemeRGBA(0.7259, 0.5579, 0.8503), /* #b98ed9 · oklch(0.715 0.115 310deg) */
            link = ThemeRGBA(0.7861, 0.6473, 0.8924), /* #c8a5e4 · oklch(0.775 0.095 310deg) */
            syntaxKeyword = ThemeRGBA(0.8368, 0.5665, 0.8265), /* #d590d3 · oklch(0.745 0.12 328deg) */
            syntaxString = ThemeRGBA(0.5714, 0.7958, 0.615), /* #92cb9d · oklch(0.79 0.088 150deg) */
            syntaxNumber = ThemeRGBA(0.9062, 0.6561, 0.4865), /* #e7a77c · oklch(0.78 0.095 55deg) */
            syntaxComment = ThemeRGBA(0.4313, 0.3932, 0.4686), /* #6e6477 · oklch(0.52 0.032 308deg) */
            syntaxType = ThemeRGBA(0.7101, 0.6644, 0.9264), /* #b5a9ec · oklch(0.77 0.095 292deg) */
            diffAddedFill = ThemeRGBA(0.0641, 0.1598, 0.101), /* #10291a · oklch(0.255 0.042 155deg) */
            diffRemovedFill = ThemeRGBA(0.213, 0.0952, 0.112), /* #36181d · oklch(0.255 0.048 12deg) */
            glassDiffAddedFill = ThemeRGBA(0.3918, 0.7289, 0.52, 0.16), /* #64ba85 · oklch(0.72 0.115 155deg) */
            glassDiffRemovedFill = ThemeRGBA(0.8704, 0.4469, 0.5096, 0.14), /* #de7282 · oklch(0.68 0.135 12deg) */
            diffAddedText = ThemeRGBA(0.5504, 0.8315, 0.6481), /* #8cd4a5 · oklch(0.81 0.098 155deg) */
            diffRemovedText = ThemeRGBA(0.9394, 0.5295, 0.5852), /* #f08795 · oklch(0.74 0.128 12deg) */
            swatchCanvas = ThemeRGBA(0.0664, 0.046, 0.0851), /* #110c16 · oklch(0.165 0.022 308deg) */
            swatchRing = ThemeRGBA(0.2791, 0.2526, 0.3051), /* #47404e · oklch(0.385 0.024 308deg) */
            swatchAccent = ThemeRGBA(0.8038, 0.6414, 0.9263), /* #cda4ec · oklch(0.78 0.11 310deg) */
        ),
    )
}
