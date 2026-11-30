package com.bbll.tv.ui

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.bbll.tv.R
import com.bbll.tv.databinding.ActivityLoginBinding
import com.bbll.tv.model.QrPollResult
import com.bbll.tv.net.Api
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 扫码登录：本地渲染二维码 → 每 2 秒轮询 → 成功后写入 Cookie 并返回。
 *
 * 注意：`qrcode/generate` 返回的 `url` 是**二维码的内容**（一个 h5 登录链接），
 * 不是图片地址，所以必须用 zxing 在本地画出来（见 QrCode.kt）。
 */
class LoginActivity : AppCompatActivity() {

    private lateinit var binding: ActivityLoginBinding
    private var job: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.retry.setOnClickListener { startLogin() }
        startLogin()
    }

    private fun startLogin() {
        job?.cancel()
        binding.qr.visibility = View.INVISIBLE
        binding.progress.visibility = View.VISIBLE
        binding.error.visibility = View.GONE
        binding.retry.visibility = View.GONE
        binding.status.text = getString(R.string.login_requesting)

        job = lifecycleScope.launch {
            try {
                val code = Api.qrGenerate()
                binding.qr.setImageBitmap(renderQr(code.url))
                binding.qr.visibility = View.VISIBLE
                binding.progress.visibility = View.GONE
                binding.status.text = getString(R.string.login_scan)

                while (isActive) {
                    delay(2000)
                    val result = Api.qrPoll(code.qrcodeKey)
                    when (result.code) {
                        QrPollResult.OK -> {
                            binding.status.text = getString(R.string.login_ok)
                            delay(400)
                            finish()
                            return@launch
                        }
                        QrPollResult.SCANNED -> binding.status.text = getString(R.string.login_confirm)
                        QrPollResult.EXPIRED -> {
                            binding.status.text = getString(R.string.login_expired)
                            binding.qr.visibility = View.INVISIBLE
                            binding.retry.visibility = View.VISIBLE
                            return@launch
                        }
                        else -> Unit // 86101 = 还没扫
                    }
                }
            } catch (e: Exception) {
                binding.status.text = ""
                binding.error.text = e.message
                binding.error.visibility = View.VISIBLE
                binding.retry.visibility = View.VISIBLE
                binding.progress.visibility = View.GONE
            }
        }
    }

    override fun onDestroy() {
        job?.cancel()
        super.onDestroy()
    }
}
