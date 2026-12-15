package app.phouse.mouse

/** Maps characters to USB HID key codes for a US keyboard layout on the computer. */
object Keymap {
    const val MOD_CTRL = 0x01
    const val MOD_SHIFT = 0x02
    const val MOD_ALT = 0x04
    const val MOD_GUI = 0x08

    const val ENTER = 0x28
    const val ESC = 0x29
    const val BACKSPACE = 0x2A
    const val TAB = 0x2B
    const val DELETE = 0x4C
    const val RIGHT = 0x4F
    const val LEFT = 0x50
    const val DOWN = 0x51
    const val UP = 0x52

    private val plain = "1234567890"
    private val shifted = "!@#$%^&*()"
    private val sym = mapOf(
        ' ' to (0x2C to false), '\n' to (ENTER to false), '\t' to (TAB to false),
        '-' to (0x2D to false), '_' to (0x2D to true),
        '=' to (0x2E to false), '+' to (0x2E to true),
        '[' to (0x2F to false), '{' to (0x2F to true),
        ']' to (0x30 to false), '}' to (0x30 to true),
        '\\' to (0x31 to false), '|' to (0x31 to true),
        ';' to (0x33 to false), ':' to (0x33 to true),
        '\'' to (0x34 to false), '"' to (0x34 to true),
        '`' to (0x35 to false), '~' to (0x35 to true),
        ',' to (0x36 to false), '<' to (0x36 to true),
        '.' to (0x37 to false), '>' to (0x37 to true),
        '/' to (0x38 to false), '?' to (0x38 to true),
        // common smart punctuation from phone keyboards
        '‘' to (0x34 to false), '’' to (0x34 to false),
        '“' to (0x34 to true), '”' to (0x34 to true),
        '–' to (0x2D to false), '—' to (0x2D to false), ' ' to (0x2C to false),
    )

    /** Returns (keycode, needsShift) or null if the character can't be typed. */
    fun lookup(c: Char): Pair<Int, Boolean>? = when (c) {
        in 'a'..'z' -> (0x04 + (c - 'a')) to false
        in 'A'..'Z' -> (0x04 + (c - 'A')) to true
        in '1'..'9' -> (0x1E + (c - '1')) to false
        '0' -> 0x27 to false
        else -> {
            val i = shifted.indexOf(c)
            if (i >= 0) lookup(plain[i])!!.first to true else sym[c]
        }
    }
}
