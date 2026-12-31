package com.archko.reader.pdf.entity

class Item(
    var title: String?,
    var page: Int,
    var level: Int = 0,
    var children: List<Item> = emptyList()
) {
    override fun toString(): String {
        return String.format("%s - %s", page, title)
    }
}
