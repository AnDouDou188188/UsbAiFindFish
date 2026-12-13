attribute vec4 aPosition;
attribute vec4 aTextureCoordinate;
varying vec2 vTextureCoord;
uniform float timeStamps;
uniform float uScale;
void main()
{
    //gl_Position = vec4(aPosition.x * uScale, aPosition.y * uScale, aPosition.zw);
    gl_Position = vec4(vec3(aPosition) * uScale, 1.0);
    vTextureCoord = aTextureCoordinate.xy;
}