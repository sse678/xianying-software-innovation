package com.xianying.beta.data.scan

data class ScanQuery(val selection: String, val args: List<String>, val sortOrder: String, val pageSize: Int)

/**
 * 分页扫描查询：_ID 断点升序 + DATE_MODIFIED 窗口（秒级）。
 * 全量核对不带时间窗口；MEDIA_TYPE 1=图片 3=视频。
 */
object ScanQueryBuilder {

    const val DEFAULT_PAGE_SIZE = 500
    private const val MAX_PAGE_SIZE = 1000

    fun build(
        lastMediaStoreId: Long,
        modifiedLowerBoundMs: Long,
        fullReconcile: Boolean,
        includeVideo: Boolean,
        pageSize: Int = DEFAULT_PAGE_SIZE,
    ): ScanQuery {
        require(lastMediaStoreId >= 0) { "invalid scan breakpoint" }
        require(pageSize in 1..MAX_PAGE_SIZE) { "invalid page size" }
        require(modifiedLowerBoundMs >= 0) { "invalid modified window" }
        val clauses = mutableListOf("_ID > ?")
        val args = mutableListOf(lastMediaStoreId.toString())
        if (!fullReconcile) {
            clauses.add("DATE_MODIFIED >= ?")
            args.add((modifiedLowerBoundMs / 1000).toString())
        }
        clauses.add(if (includeVideo) "MEDIA_TYPE IN (1, 3)" else "MEDIA_TYPE = 1")
        return ScanQuery(clauses.joinToString(" AND "), args, "_ID ASC", pageSize)
    }
}
