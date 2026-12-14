package games.rednblack.miniaudio.config;

/**
 * Configuration class for MiniAudio Sound
 *
 * @author fgnm
 */
public class MASoundConfiguration {
    public short flags = 0;
    public short volumeSmoothTimeInPCMFrames = 0;
    public short initialSeekPointInPCMFrames = 0;
    public long rangeBegInPCMFrames = 0;
    public long rangeEndInPCMFrames = 0;
    public long loopPointBegInPCMFrames = 0;
    public long loopPointEndInPCMFrames = 0;
}
