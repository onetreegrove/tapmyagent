package com.tapmyagent.android.data.local

import android.content.Context
import com.tapmyagent.android.domain.PendingDelivery
import com.tapmyagent.android.domain.ReceiptStore

internal class MessageReceipts(context: Context) : ReceiptStore {
    private val store = context.getSharedPreferences("pending_delivery", Context.MODE_PRIVATE)

    override fun read(key: String): PendingDelivery? {
        val value = store.getString(key, null) ?: return null
        val id = value.substringBefore('|')
        return PendingDelivery(id.removePrefix("!"), value.substringAfter('|').ifEmpty { null }, id.startsWith("!"))
    }

    // The KTX helper discards the commit result. Never send after a failed receipt write.
    @android.annotation.SuppressLint("UseKtx")
    override fun write(key: String, value: PendingDelivery?) {
        val editor = store.edit()
        if (value == null) editor.remove(key)
        else editor.putString(key, (if (value.confirmed) "!" else "") + value.clientId + "|" + value.turnId.orEmpty())
        check(editor.commit()) { "无法保存消息发送记录" }
    }
}
