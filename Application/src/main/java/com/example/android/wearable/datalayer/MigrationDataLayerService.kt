package com.example.android.wearable.datalayer

import android.util.Log
import com.example.android.wearable.datalayer.MainActivity.Companion.COUNT_PATH
import com.example.android.wearable.datalayer.MainActivity.Companion.IMAGE_PATH
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataItemBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await


class MigrationDataLayerService : WearableListenerService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val dataClient by lazy { Wearable.getDataClient(this) }
    private val nodeClient by lazy { Wearable.getNodeClient(this) }

    override fun onNodeMigrated(nodeId: String, archive: DataItemBuffer) {
        super.onNodeMigrated(nodeId, archive)

        Log.i(TAG, "Migrating ${archive.count} items")
        Log.i(TAG, "From: $nodeId")

        val dataItemsToHandle = archive.use { buffer ->
            buffer.map { dataItem ->
                Log.i(TAG, "Preparing ${dataItem.uri.path}")
                dataItem.freeze()
            }
        }

        runBlocking {
            Log.i(TAG, "Migrating items")
            Log.i(TAG, "To: ${getLocalNode().displayName} - ${getLocalNode().id}")

            dataItemsToHandle.forEach { archiveItem ->
                try {
                    migrateDataItem(archiveItem)
                } catch (e: ApiException) {
                    Log.e(TAG, "Error migrating data item: ${archiveItem.uri.path}", e)
                }
            }
            Log.i(TAG, "Migration complete")
        }
    }

    private suspend fun migrateDataItem(dataItem: DataItem) {
        val data = dataItem.data ?: return
        val path = dataItem.uri.path ?: return

        Log.i(TAG, "Restoring $path to new device.")
        when (path) {
            IMAGE_PATH -> {
                val srcDataMapItem = DataMapItem.fromDataItem(dataItem)
                dataClient
                    .putDataItem(
                        PutDataMapRequest
                            .create(path)
                            .apply {
                                dataMap.putAll(srcDataMapItem.dataMap)
                            }.asPutDataRequest()
                    ).await()
            }
            COUNT_PATH -> {
                dataClient
                    .putDataItem(
                        PutDataRequest.create(path).setData(data)
                    ).await()
            }
        }
    }

    private suspend fun getLocalNode(): Node = nodeClient.localNode.await()

    companion object {
        private const val TAG = "MigrationDataLayerService"
    }
}
