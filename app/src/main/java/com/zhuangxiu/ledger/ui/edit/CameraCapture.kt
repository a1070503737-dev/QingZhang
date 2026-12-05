package com.zhuangxiu.ledger.ui.edit

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.zhuangxiu.ledger.ui.components.LedgerButton
import com.zhuangxiu.ledger.ui.components.LedgerIconButton
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun CameraCaptureDialog(
    createFile: () -> File,
    onCaptured: (File) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var asked by remember { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        asked = true
    }
    LaunchedEffect(Unit) { if (!granted) permissionLauncher.launch(Manifest.permission.CAMERA) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            if (granted) {
                CameraContent(createFile, onCaptured, onDismiss)
            } else if (asked) {
                Column(
                    Modifier
                        .align(Alignment.Center)
                        .padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("需要相机权限才能拍摄凭证，请在系统设置中允许。", color = Color.White)
                    Spacer(Modifier.height(16.dp))
                    LedgerButton(onClick = onDismiss) { Text("知道了") }
                }
            }
            LedgerIconButton(
                onClick = onDismiss,
                size = 44.dp,
                tint = Color.White,
                modifier = Modifier
                    .statusBarsPadding()
                    .padding(12.dp),
            ) {
                Icon(Icons.Outlined.Close, contentDescription = "关闭", tint = Color.White)
            }
        }
    }
}

internal fun resolvePreferredCameraSelector(
    hasBackCamera: Boolean,
    hasFrontCamera: Boolean,
): CameraSelector? = when {
    hasBackCamera -> CameraSelector.DEFAULT_BACK_CAMERA
    hasFrontCamera -> CameraSelector.DEFAULT_FRONT_CAMERA
    else -> null
}

@Composable
private fun CameraContent(
    createFile: () -> File,
    onCaptured: (File) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentCreateFile by rememberUpdatedState(createFile)
    val currentOnCaptured by rememberUpdatedState(onCaptured)
    val active = remember { AtomicBoolean(true) }
    var capturing by remember { mutableStateOf(false) }
    var cameraReady by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf<String?>(null) }

    val controller = remember(context) {
        LifecycleCameraController(context.applicationContext).apply {
            setEnabledUseCases(CameraController.IMAGE_CAPTURE)
        }
    }

    DisposableEffect(controller, lifecycleOwner) {
        active.set(true)
        cameraReady = false
        cameraError = null
        val mainExecutor = ContextCompat.getMainExecutor(context)
        controller.initializationFuture.addListener(
            {
                if (!active.get()) return@addListener
                try {
                    controller.initializationFuture.get()
                    val selector = resolvePreferredCameraSelector(
                        hasBackCamera = controller.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA),
                        hasFrontCamera = controller.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA),
                    )
                    if (selector == null) {
                        cameraError = "当前设备没有可用的摄像头"
                        return@addListener
                    }
                    controller.cameraSelector = selector
                    controller.bindToLifecycle(lifecycleOwner)
                    cameraReady = true
                } catch (_: Exception) {
                    if (active.get()) cameraError = "相机初始化失败，请返回重试"
                }
            },
            mainExecutor,
        )
        onDispose {
            active.set(false)
            controller.unbind()
        }
    }

    Box(Modifier.fillMaxSize()) {
        AndroidView(
            factory = { ctx ->
                PreviewView(ctx).apply {
                    scaleType = PreviewView.ScaleType.FIT_CENTER
                    this.controller = controller
                }
            },
            update = { preview ->
                if (preview.controller !== controller) preview.controller = controller
            },
            modifier = Modifier.fillMaxSize(),
        )
        cameraError?.let { message ->
            Column(
                Modifier
                    .align(Alignment.Center)
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(message, color = Color.White)
                Spacer(Modifier.height(16.dp))
                LedgerButton(onClick = onDismiss) { Text("返回") }
            }
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 32.dp)
                .size(88.dp)
                .background(Color.White.copy(alpha = 0.16f), CircleShape)
                .border(
                    width = 2.dp,
                    color = Color.White,
                    shape = CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            LedgerIconButton(
                onClick = {
                    if (!cameraReady || capturing || cameraError != null) return@LedgerIconButton
                    capturing = true
                    val file = try {
                        currentCreateFile()
                    } catch (_: Exception) {
                        capturing = false
                        cameraError = "无法创建照片文件，请检查剩余空间"
                        return@LedgerIconButton
                    }
                    try {
                        controller.takePicture(
                            ImageCapture.OutputFileOptions.Builder(file).build(),
                            ContextCompat.getMainExecutor(context),
                            object : ImageCapture.OnImageSavedCallback {
                                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                                    if (!active.get()) {
                                        file.delete()
                                        return
                                    }
                                    capturing = false
                                    currentOnCaptured(file)
                                }

                                override fun onError(exception: ImageCaptureException) {
                                    file.delete()
                                    if (active.get()) {
                                        capturing = false
                                        cameraError = "拍照失败，请返回重试"
                                    }
                                }
                            },
                        )
                    } catch (_: Exception) {
                        file.delete()
                        capturing = false
                        cameraError = "相机尚未就绪，请返回重试"
                    }
                },
                enabled = cameraReady && !capturing && cameraError == null,
                size = 70.dp,
                tint = Color.White,
            ) {
                if (capturing) {
                    CircularProgressIndicator(Modifier.size(28.dp), color = Color.White, strokeWidth = 3.dp)
                } else {
                    Icon(Icons.Outlined.PhotoCamera, contentDescription = "拍照", modifier = Modifier.size(30.dp))
                }
            }
        }
    }
}
