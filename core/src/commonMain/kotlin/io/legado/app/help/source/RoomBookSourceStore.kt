package io.legado.app.help.source

import io.legado.app.data.AppDbProviders
import io.legado.app.data.entities.BookSource

/**
 * [BookSourceStore] 的 Room 实现（薄适配 `book_sources` 表）。
 *
 * 只暴露同步所需的最小读写面：整表读、批量插入（REPLACE）、批量更新、按地址批量删除。
 * 分批由 [syncBookSources] 负责（999/SQLite 绑定上限），这里不做二次切分。
 */
class RoomBookSourceStore : BookSourceStore {

    private val dao get() = AppDbProviders.get().bookSourceDao

    override suspend fun all(): List<BookSource> = dao.all()

    override suspend fun insert(sources: List<BookSource>) {
        if (sources.isEmpty()) return
        dao.insert(*sources.toTypedArray())
    }

    override suspend fun update(sources: List<BookSource>) {
        if (sources.isEmpty()) return
        dao.update(*sources.toTypedArray())
    }

    override suspend fun delete(urls: List<String>) {
        if (urls.isEmpty()) return
        dao.deleteIn(urls)
    }
}
