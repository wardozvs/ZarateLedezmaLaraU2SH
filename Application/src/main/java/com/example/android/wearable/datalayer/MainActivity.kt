package com.example.android.wearable.datalayer

import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.AvailabilityException
import com.google.android.gms.common.api.GoogleApi
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext


@SuppressLint("VisibleForTests")
class MainActivity : ComponentActivity() {
    private val nodeClient by lazy { Wearable.getNodeClient(this) }
    private val dataClient by lazy { Wearable.getDataClient(this) }
    private val messageClient by lazy { Wearable.getMessageClient(this) }
    private val capabilityClient by lazy { Wearable.getCapabilityClient(this) }

    private val isCameraSupported by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    }

    private val clientDataViewModel by viewModels<ClientDataViewModel>()

    private val takePhotoLauncher =
        registerForActivityResult(
            ActivityResultContracts.TakePicturePreview()
        ) { bitmap ->
            clientDataViewModel.onPictureTaken(bitmap = bitmap)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        var count = 0

        lifecycleScope.launch {
            if (isAvailable(capabilityClient)) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    var lastTriggerTime = Instant.now() - (countInterval - Duration.ofSeconds(1))
                    while (isActive) {
                        delay(
                            Duration
                                .between(Instant.now(), lastTriggerTime + countInterval)
                                .toMillis()
                        )
                        lastTriggerTime = Instant.now()
                        sendCount(count)
                        count++
                    }
                }
            }
        }

        lifecycleScope.launch {
            if (isAvailable(dataClient)) {
                val initialImage = loadInitialImage()
                initialImage?.let {
                    clientDataViewModel.onPictureTaken(it)
                }
            }
        }

        setContent {
            MaterialTheme {
                var apiAvailable by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    apiAvailable = isAvailable(capabilityClient)
                }
                MainApp(
                    image = clientDataViewModel.image,
                    isCameraSupported = isCameraSupported,
                    onTakePhotoClick = ::takePhoto,
                    onSendPhotoClick = ::sendPhoto
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        dataClient.addListener(clientDataViewModel)
        messageClient.addListener(clientDataViewModel)
        capabilityClient.addListener(
            clientDataViewModel,
            Uri.parse("wear://"),
            CapabilityClient.FILTER_REACHABLE
        )

        if (isCameraSupported) {
            lifecycleScope.launch {
                try {
                    capabilityClient.addLocalCapability(CAMERA_CAPABILITY).await()
                } catch (cancellationException: CancellationException) {
                    throw cancellationException
                } catch (exception: Exception) {
                    Log.e(TAG, "Could not add capability: $exception")
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        dataClient.removeListener(clientDataViewModel)
        messageClient.removeListener(clientDataViewModel)
        capabilityClient.removeListener(clientDataViewModel)

        lifecycleScope.launch {
            withContext(NonCancellable) {
                try {
                    capabilityClient.removeLocalCapability(CAMERA_CAPABILITY).await()
                } catch (exception: Exception) {
                    Log.e(TAG, "Could not remove capability: $exception")
                }
            }
        }
    }

    private fun startWearableActivity() {
        lifecycleScope.launch {
            try {
                val nodes =
                    capabilityClient
                        .getCapability(WEAR_CAPABILITY, CapabilityClient.FILTER_REACHABLE)
                        .await()
                        .nodes

                nodes
                    .map { node ->
                        async {
                            messageClient
                                .sendMessage(node.id, START_ACTIVITY_PATH, byteArrayOf())
                                .await()
                        }
                    }.awaitAll()

                Log.d(TAG, "Actividad iniciada")
            } catch (cancellationException: CancellationException) {
                throw cancellationException
            } catch (exception: Exception) {
                Log.d(TAG, "Fallo al iniciar actividad: $exception")
            }
        }
    }

    private suspend fun loadInitialImage(): Bitmap? {
        try {
            val uri = buildUri(IMAGE_PATH) ?: return null

            val dataItem = dataClient.getDataItem(uri).await()
            dataItem.data?.let {
                val dataMapItem = DataMapItem.fromDataItem(dataItem)
                val asset = dataMapItem.dataMap.getAsset(IMAGE_KEY)
                asset?.let {
                    val assetResponse = dataClient.getFdForAsset(asset).await()
                    return assetResponse.fdForAsset.use { fd ->
                        BitmapFactory.decodeFileDescriptor(fd.fileDescriptor)
                    }
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "loadInitialImage failed", e)
        }
        return null
    }

    private suspend fun buildUri(dataPath: String): Uri? {
        val node = nodeClient.localNode.await()
        return node?.let { it ->
            Uri
                .Builder()
                .scheme(WEAR_SCHEME)
                .authority(it.id)
                .path(dataPath)
                .build()
        }
    }

    private fun takePhoto() {
        if (!isCameraSupported) return
        takePhotoLauncher.launch(null)
    }

    private fun sendPhoto() {
        lifecycleScope.launch {
            try {
                val image = clientDataViewModel.image ?: return@launch
                val imageAsset = image.toAsset()
                val request =
                    PutDataMapRequest
                        .create(IMAGE_PATH)
                        .apply {
                            dataMap.putAsset(IMAGE_KEY, imageAsset)
                            dataMap.putLong(TIME_KEY, Instant.now().epochSecond)
                        }.asPutDataRequest()
                        .setUrgent()

                val result = dataClient.putDataItem(request).await()

                Log.d(TAG, "DataItem saved: $result")
            } catch (cancellationException: CancellationException) {
                throw cancellationException
            } catch (exception: Exception) {
                Log.d(TAG, "Saving DataItem failed: $exception")
            }
        }
    }

    private suspend fun sendCount(count: Int) {
        try {
            val request =
                PutDataMapRequest
                    .create(COUNT_PATH)
                    .apply {
                        dataMap.putInt(COUNT_KEY, count)
                    }.asPutDataRequest()
                    .setUrgent()

            val result = dataClient.putDataItem(request).await()

            Log.d(TAG, "DataItem saved: $result")
        } catch (cancellationException: CancellationException) {
            throw cancellationException
        } catch (exception: Exception) {
            Log.d(TAG, "Saving DataItem failed: $exception")
        }
    }
    private suspend fun Bitmap.toAsset(): Asset = withContext(Dispatchers.Default) {
        ByteArrayOutputStream().use { byteStream ->
            compress(Bitmap.CompressFormat.PNG, 100, byteStream)
            Asset.createFromBytes(byteStream.toByteArray())
        }
    }
    private suspend fun isAvailable(api: GoogleApi<*>): Boolean = try {
        GoogleApiAvailability
            .getInstance()
            .checkApiAvailability(api)
            .await()

        true
    } catch (e: AvailabilityException) {
        Log.d(
            TAG,
            "${api.javaClass.simpleName} La API no está disponible en este celular."
        )
        false
    }

    companion object {
        const val COUNT_PATH = "/count"
        const val IMAGE_PATH = "/image"

        private const val TAG = "MainActivity"
        private const val START_ACTIVITY_PATH = "/start-activity"
        private const val IMAGE_KEY = "photo"
        private const val TIME_KEY = "time"
        private const val COUNT_KEY = "count"
        private const val CAMERA_CAPABILITY = "camera"
        private const val WEAR_CAPABILITY = "wear"
        private const val WEAR_SCHEME = "wear"

        private val countInterval = Duration.ofSeconds(5)
    }
}
