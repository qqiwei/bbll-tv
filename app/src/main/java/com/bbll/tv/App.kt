package com.bbll.tv

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.bbll.tv.net.Bili
import okhttp3.OkHttpClient

class App : Application(), ImageLoaderFactory {

    override fun onCreate() {
        super.onCreate()
        Bili.init(this)
    }

    /** B 站图床校验 Referer，缺了就是 403。 */
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient {
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    chain.proceed(
                        chain.request().newBuilder()
                            .header("Referer", "https://www.bilibili.com/")
                            .header("User-Agent", Bili.UA)
                            .build()
                    )
                }
                .build()
        }
        .crossfade(true)
        .build()
}
