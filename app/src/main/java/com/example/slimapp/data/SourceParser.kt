package com.example.slimapp.data

object SourceParser {

    private val urlRegex = Regex("""https?://[^\s#"'<>\\]+""", RegexOption.IGNORE_CASE)

    fun parse(rawText: String): List<ChannelItem> {
        var currentGroup = "默认频道"
        val mergedMap = LinkedHashMap<String, MutableChannelBuilder>()

        rawText.lineSequence().forEach { rawLine ->
            val line = rawLine.trim().removePrefix("\uFEFF")
            if (line.isEmpty() || line.startsWith("#EXTM3U") || line.startsWith("#EXTINF")) {
                return@forEach
            }

            if (line.endsWith(",#genre#", ignoreCase = true)) {
                val groupName = line.substringBeforeLast(",#genre#").trim()
                if (groupName.isNotEmpty()) {
                    currentGroup = groupName
                }
                return@forEach
            }

            val commaIndex = line.indexOf(',')
            if (commaIndex <= 0 || commaIndex >= line.length - 1) {
                return@forEach
            }

            val channelName = line.substring(0, commaIndex).trim()
            val urlPart = line.substring(commaIndex + 1).trim()
            if (channelName.isEmpty() || urlPart.isEmpty()) {
                return@forEach
            }

            val extractedUrls = extractCleanUrls(urlPart)
            if (extractedUrls.isEmpty()) {
                return@forEach
            }

            val key = "$currentGroup\u0000$channelName"
            val builder = mergedMap.getOrPut(key) {
                MutableChannelBuilder(group = currentGroup, name = channelName)
            }
            extractedUrls.forEach { cleanUrl ->
                builder.addUrl(cleanUrl)
            }
        }

        var nextId = 1L
        return mergedMap.values.map { builder ->
            ChannelItem(
                id = nextId++,
                group = builder.group,
                name = builder.name,
                urls = builder.urls.toList(),
                isFavorite = false
            )
        }
    }

    private fun extractCleanUrls(rawUrlSegment: String): List<String> {
        val result = ArrayList<String>()
        rawUrlSegment.split('#').forEach { piece ->
            val matches = urlRegex.findAll(piece)
            for (m in matches) {
                val cleaned = m.value.trimEnd(',', ';', ')', ']')
                if (cleaned.startsWith("http://", ignoreCase = true) ||
                    cleaned.startsWith("https://", ignoreCase = true)
                ) {
                    if (!result.contains(cleaned)) {
                        result.add(cleaned)
                    }
                }
            }
        }
        return result
    }

    private class MutableChannelBuilder(
        val group: String,
        val name: String
    ) {
        val urls = LinkedHashSet<String>()
        fun addUrl(url: String) {
            urls.add(url)
        }
    }
}
