
package com.ayf.ausbc.callback
interface ICaptureCallBack {
    fun onBegin()
    fun onError(error: String?)
    fun onComplete(path: String?)
}