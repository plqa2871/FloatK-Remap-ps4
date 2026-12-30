package com.example.floatingk

/** نافذة تعديل سريعة تنفتح فوق اللعبة من الإشعار (نفس محرر التطبيق بس مصغّر). */
class QuickEditActivity : MainActivity() {
    override val quick: Boolean get() = true
}
