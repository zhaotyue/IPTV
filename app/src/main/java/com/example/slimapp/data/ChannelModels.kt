package com.example.slimapp.data

data class ChannelItem(
    val id: Long,
    val group: String,
    val name: String,
    val urls: List<String>,
    val isFavorite: Boolean = false
)
