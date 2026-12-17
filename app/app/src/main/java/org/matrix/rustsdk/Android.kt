package org.matrix.rustsdk

import android.content.Context

/**
 * Точка входа JNI, которую ждёт libmatrix_sdk_ffi (Java_org_matrix_rustsdk_Android_init):
 * сохраняет JavaVM и Context для rustls-platform-verifier. Без вызова любой
 * HTTPS-запрос SDK падает с "Expect rustls-platform-verifier to be initialized".
 * Пакет и имя задаёт библиотека, класса в её AAR нет.
 */
object Android {
    @JvmStatic
    external fun init(context: Context)
}
