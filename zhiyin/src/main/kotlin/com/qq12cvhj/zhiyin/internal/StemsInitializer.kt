package com.qq12cvhj.zhiyin.internal

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import com.qq12cvhj.zhiyin.Zhiyin

/** ContentProvider trick: gives the library an Application context without extra API. */
class ZhiyinInitializer : ContentProvider() {
    override fun onCreate(): Boolean {
        context?.applicationContext?.let { Zhiyin.attach(it) }
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?): Int = 0
}
