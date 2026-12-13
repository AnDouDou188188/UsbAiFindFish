
package com.ayf.ausbc.render.effect

import android.content.Context
import android.opengl.GLES20
import com.ayf.ausbc.R
import com.ayf.ausbc.render.effect.bean.CameraEffect


/** Zoom effect
 *
 * @author Created by ayf on 2022/01/28
 */
class EffectZoom(context: Context) : AbstractEffect(context) {

    private var mTimeStampsHandler = -1
    private  var scaleSize=1f;

   override fun  setScaleSize(scaleSize: Float)
    {
        this.scaleSize =scaleSize;
    }
    override fun getId(): Int = ID

    override fun getClassifyId(): Int = CameraEffect.CLASSIFY_ID_ANIMATION

    override fun init() {
        mTimeStampsHandler = GLES20.glGetUniformLocation(mProgram, "uScale")
    }



    override fun beforeDraw() {
        GLES20.glUniform1f(mTimeStampsHandler, scaleSize)
    }

    override fun getVertexSourceId(): Int = R.raw.effect_zoom_vertex

    override fun getFragmentSourceId(): Int  = R.raw.base_fragment

    companion object {
        const val ID = 500
    }
}