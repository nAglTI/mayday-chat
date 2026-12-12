package org.debs.kalog.feature.chat.presentation.media

import com.sun.jna.Platform
import com.sun.jna.platform.win32.User32

internal class DesktopTalkInput : RoomTalkInput {
    override val keys = if (!Platform.isWindows()) emptyList() else buildList {
        add(TalkKey(0x05, "Mouse 4 · Back", "Мышь 4 · Назад"))
        add(TalkKey(0x06, "Mouse 5 · Forward", "Мышь 5 · Вперёд"))
        add(TalkKey(0x04, "Middle mouse", "Средняя кнопка мыши"))
        add(TalkKey(0x10, "Shift"))
        add(TalkKey(0xA0, "Left Shift", "Левый Shift"))
        add(TalkKey(0xA1, "Right Shift", "Правый Shift"))
        add(TalkKey(0x11, "Ctrl"))
        add(TalkKey(0xA2, "Left Ctrl", "Левый Ctrl"))
        add(TalkKey(0xA3, "Right Ctrl", "Правый Ctrl"))
        add(TalkKey(0x12, "Alt"))
        add(TalkKey(0xA4, "Left Alt", "Левый Alt"))
        add(TalkKey(0xA5, "Right Alt", "Правый Alt"))
        add(TalkKey(0, "On-screen button", "Кнопка на экране"))
        add(TalkKey(0x20, "Space", "Пробел"))
        add(TalkKey(0x14, "Caps Lock"))
        add(TalkKey(0x08, "Backspace"))
        add(TalkKey(0x13, "Pause"))
        add(TalkKey(0x90, "Num Lock"))
        add(TalkKey(0xc0, "Grave / Tilde", "Ё / тильда"))
        add(TalkKey(0xba, "Semicolon", "Ж / точка с запятой"))
        add(TalkKey(0xdb, "Left bracket", "Х / левая скобка"))
        add(TalkKey(0xdd, "Right bracket", "Ъ / правая скобка"))
        add(TalkKey(0xde, "Quote", "Э / кавычка"))
        add(TalkKey(0xbc, "Comma", "Б / запятая"))
        add(TalkKey(0xbe, "Period", "Ю / точка"))
        add(TalkKey(0xbf, "Slash", "Косая черта"))
        add(TalkKey(0xdc, "Backslash", "Обратная косая черта"))
        add(TalkKey(0xbd, "Minus", "Минус"))
        add(TalkKey(0xbb, "Plus / Equals", "Плюс / равно"))
        for (code in 0x70..0x87) add(TalkKey(code, "F" + (code - 0x6f)))
        for (key in 'A'..'Z') add(TalkKey(key.code, key.toString()))
        for (key in '0'..'9') add(TalkKey(key.code, key.toString()))
        for (number in 0..9) add(TalkKey(0x60 + number, "Num " + number))
        addAll(listOf(TalkKey(0x09, "Tab"), TalkKey(0x0d, "Enter"), TalkKey(0x2d, "Insert"),
            TalkKey(0x2e, "Delete"), TalkKey(0x24, "Home"), TalkKey(0x23, "End"),
            TalkKey(0x21, "Page Up"), TalkKey(0x22, "Page Down"), TalkKey(0x25, "←"),
            TalkKey(0x26, "↑"), TalkKey(0x27, "→"), TalkKey(0x28, "↓"),
            TalkKey(0x6a, "Num *"), TalkKey(0x6b, "Num +"), TalkKey(0x6d, "Num −"),
            TalkKey(0x6e, "Num ."), TalkKey(0x6f, "Num /"), TalkKey(0x91, "Scroll Lock")))
    }

    override fun down(code: Int) = code != 0 && Platform.isWindows() && User32.INSTANCE.GetAsyncKeyState(code) < 0
}
