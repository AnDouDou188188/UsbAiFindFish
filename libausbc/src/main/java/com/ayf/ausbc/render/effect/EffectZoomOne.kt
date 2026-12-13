
package com.ayf.ausbc.render.effect

import android.content.Context
import android.opengl.GLES20
import com.ayf.ausbc.R
import com.ayf.ausbc.render.effect.bean.CameraEffect


/** Zoom effect
 *
 * @author Created by ayf on 2022/01/28
 */
class EffectZoomOne(context: Context) : AbstractEffect(context) {

    private var mTimeStampsHandler = -1
    private var mTimeCount = 0
    override fun getId(): Int = ID
    override fun setScaleSize(scaleSize: Float){


    }
    override fun getClassifyId(): Int = CameraEffect.CLASSIFY_ID_ANIMATION

    override fun init() {
        //mTimeStampsHandler = GLES20.glGetUniformLocation(mProgram, "timeStamps")
        mTimeStampsHandler = GLES20.glGetUniformLocation(mProgram, "uScale")
    }



    override fun beforeDraw() {
        GLES20.glUniform1f(mTimeStampsHandler, 1.5f)
    }

    override fun getVertexSourceId(): Int = R.raw.effect_zoom_vertex

    override fun getFragmentSourceId(): Int  = R.raw.base_fragment

    companion object {
        const val ID = 300
    }
}