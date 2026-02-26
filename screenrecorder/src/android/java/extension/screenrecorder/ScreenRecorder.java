package extension.screenrecorder;

import java.io.File;
import java.io.IOException;
import java.util.Hashtable;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.media.MediaRecorder;
import android.os.AsyncTask;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Message;
import android.view.Surface;

import extension.screenrecorder.Utils.Scheme;
import extension.screenrecorder.Utils.Table;

@SuppressWarnings("unused")
public class ScreenRecorder implements MuxerTask.Callback {
	private Activity activity;
	private MediaRecorder media_recorder;
	private CircularEncoder circular_encoder;
	private String circular_encoder_exception;
	private boolean is_circular_encoder_initializing = false;
	private boolean is_initialized = false;
	private boolean is_recording_boolean = false;
	private boolean use_media_recorder = false;
	private int lua_listener = Lua.REFNIL;
	private int lua_script_instance = Lua.REFNIL;
	private boolean is_write_external_storage_permission_granted = false;
	private int width, height;
	private Utils.LuaLightuserdata render_target;
	private double x_scale, y_scale;
	private boolean skip_frame = false;
	private String current_output_filename = null;
	private static final String SCREENRECORDER = "screenrecorder";
	private static final String EVENT_PHASE = "phase";
	private static final String EVENT_INIT = "init";
	private static final String EVENT_MUXED = "muxed";
	private static final String EVENT_RECORDED = "recorded";
	private static final String EVENT_IS_ERROR = "is_error";
	private static final String EVENT_ERROR_MESSAGE = "error_message";
	private static final String EVENT_PATH = "path";

	@SuppressWarnings({"JniMissingFunction", "BooleanMethodIsAlwaysInverted"})
	private native boolean init_native(int width, int height, long render_target, double x_scale, double y_scale);
	@SuppressWarnings("JniMissingFunction")
	private native void start_native();
	@SuppressWarnings("JniMissingFunction")
	private native void stop_native();

	@SuppressWarnings("unused")
	public ScreenRecorder(android.app.Activity main_activity) {
		activity = main_activity;
		Utils.setTag(SCREENRECORDER);
	}

	@SuppressWarnings("unused")
	public void extension_finalize(long L) {
		if (media_recorder != null) {
			media_recorder.release();
			media_recorder = null;
		}
	}

	@SuppressWarnings("unused")
	public void update(long L) {
		if (!use_media_recorder) {
			if (is_recording_boolean) {
				if (skip_frame) {
					skip_frame = false;
				} else {
					circular_encoder.drain_encoder();
					skip_frame = true;
				}
			} else if (is_circular_encoder_initializing) {
				circular_encoder_init_complete();
			}
		}
		Utils.executeTasks(L);
	}

	@SuppressWarnings("unused")
	public Surface get_encoder_surface() {
		Surface rs;
		if (use_media_recorder) {
			rs = media_recorder.getSurface();
		} else {
			rs = circular_encoder.get_input_surface();
		}
		return rs;
	}

	@SuppressWarnings("BooleanMethodIsAlwaysInverted")
	private boolean check_is_initialized() {
		if (is_initialized) {
			return true;
		} else {
			Utils.log("The extension is not initialized.");
			return false;
		}
	}

	private String resolveOutputFilename(String filename) {
		Utils.log("ScreenRecorder: resolveOutputFilename called with filename: " + filename);
		if (filename == null || filename.length() == 0) {
			filename = "recording.mp4";
		}
		if (filename.startsWith("content:")) {
			Utils.log("ScreenRecorder: resolveOutputFilename - It's a content URI, returning as-is: " + filename);
			return filename;
		}
		File target = new File(filename);
		boolean isAbsolute = target.isAbsolute();
		Utils.log("ScreenRecorder: resolveOutputFilename - isAbsolute: " + isAbsolute);
		
		File filesDir = activity.getFilesDir();
		File externalDir = activity.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
		if (externalDir == null) {
			externalDir = activity.getExternalFilesDir(null);
		}
		if (externalDir == null) {
			externalDir = filesDir;
		}
		
		Utils.log("ScreenRecorder: resolveOutputFilename - filesDir: " + (filesDir != null ? filesDir.getAbsolutePath() : "null"));
		Utils.log("ScreenRecorder: resolveOutputFilename - externalDir: " + (externalDir != null ? externalDir.getAbsolutePath() : "null"));
		
		String baseName = target.getName();
		if (baseName == null || baseName.length() == 0) {
			baseName = "recording.mp4";
		}
		
		boolean isUnderAppDir = false;
		try {
			String targetPath = target.getCanonicalPath();
			String filesPath = filesDir != null ? filesDir.getCanonicalPath() : null;
			String externalPath = externalDir != null ? externalDir.getCanonicalPath() : null;
			if (filesPath != null && targetPath.startsWith(filesPath)) {
				isUnderAppDir = true;
			}
			if (!isUnderAppDir && externalPath != null && targetPath.startsWith(externalPath)) {
				isUnderAppDir = true;
			}
		} catch (IOException e) {
			isUnderAppDir = false;
		}
		
		Utils.log("ScreenRecorder: resolveOutputFilename - isUnderAppDir: " + isUnderAppDir);
		
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && (!isAbsolute || !isUnderAppDir)) {
			target = new File(externalDir, baseName);
		} else if (!isAbsolute) {
			target = new File(externalDir, baseName);
		}
		
		File parent = target.getParentFile();
		if (parent != null && !parent.exists()) {
			Utils.log("ScreenRecorder: resolveOutputFilename - Creating parent directory: " + parent.getAbsolutePath());
			parent.mkdirs();
		}
		
		String result = target.getAbsolutePath();
		Utils.log("ScreenRecorder: resolveOutputFilename - Final path: " + result);
		
		File testFile = new File(result);
		Utils.log("ScreenRecorder: resolveOutputFilename - File exists: " + testFile.exists() + ", parent exists: " + (testFile.getParentFile() != null ? testFile.getParentFile().exists() : false));
		
		return result;
	}

	@SuppressLint("ObsoleteSdkInt")
	private int init(long L) {
		Utils.log("ScreenRecorder: init called");
		Utils.checkArgCount(L, 1);
		Scheme scheme = new Scheme()
				.string("filename")
				.number("width")
				.number("height")
				.number("render_target")
				.number("x_scale")
				.number("y_scale")
				.number("fps")
				.number("iframe")
				.number("bitrate")
				.number("duration")
				.function("listener");

		Table params = new Table(L, 1).parse(scheme);
		final String filename = params.getStringNotNull("filename");
		Utils.log("ScreenRecorder: init - Input filename: " + filename);
		
		final String outputFilename = resolveOutputFilename(filename);
		current_output_filename = outputFilename;
		Utils.log("ScreenRecorder: init - Resolved output filename: " + current_output_filename);
		
		width = params.getInteger("width", 1280);
		height = params.getInteger("height", 720);
		Utils.log("ScreenRecorder: init - width: " + width + ", height: " + height);
		
		Long rtPtr = params.getLong("render_target");
		if (rtPtr != null) {
			render_target = new Utils.LuaLightuserdata(rtPtr);
			Utils.log("ScreenRecorder: init - Got render_target as number: " + rtPtr);
		} else {
			render_target = params.getLightuserdataNotNull("render_target");
			Utils.log("ScreenRecorder: init - Got render_target as lightuserdata: " + render_target.pointer);
		}
		
		x_scale = params.getDouble("x_scale", 1);
		y_scale = params.getDouble("y_scale", 1);
		final int fps = params.getInteger("fps", 30);
		final int iframe = params.getInteger("iframe", 1);
		final int bitrate = params.getInteger("bitrate", 2 * 1024 * 1024);
		final Integer duration = params.getInteger("duration");
		lua_listener = params.getFunction("listener", Lua.REFNIL);

		if (lua_script_instance != Lua.REFNIL) {
			Lua.unref(L, Lua.REF_OWNER, lua_script_instance);
		}
		Lua.dmscript_getinstance(L);
		lua_script_instance = Lua.ref(L, Lua.REF_OWNER);

		if (android.os.Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
			Utils.log("ScreenRecorder: init - Android API too low");
			Hashtable<Object,Object> event = Utils.newEvent(SCREENRECORDER);
			event.put(EVENT_PHASE, EVENT_INIT);
			event.put(EVENT_IS_ERROR, true);
			event.put(EVENT_ERROR_MESSAGE, "Screenrecorder requires Android API 21 or higher.");
			Utils.dispatchEvent(lua_listener, lua_script_instance, event, true);
			return 0;
		}

		use_media_recorder = duration == null;
		Utils.log("ScreenRecorder: init - use_media_recorder: " + use_media_recorder);

		if (use_media_recorder) {
			Utils.log("ScreenRecorder: init - Initializing MediaRecorder");
			media_recorder = new MediaRecorder();
			media_recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
			media_recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
			media_recorder.setOutputFile(outputFilename);
			media_recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
			media_recorder.setVideoEncodingBitRate(bitrate);
			media_recorder.setVideoFrameRate(fps);
			media_recorder.setVideoSize(width, height);
			String error_message = "";
			boolean is_error = false;
			try {
				Utils.log("ScreenRecorder: init - Preparing MediaRecorder");
				media_recorder.prepare();
				Utils.log("ScreenRecorder: init - MediaRecorder prepared successfully");
			} catch (IOException e) {
				is_error = true;
				error_message = "Failed to prepare media recorder: " + e.toString();
				Utils.log("ScreenRecorder: init - MediaRecorder prepare failed: " + e.toString());
			}
			if (!is_error) {
				Utils.log("ScreenRecorder: init - Calling init_native");
				is_error = !init_native(width, height, render_target.pointer, x_scale, y_scale);
				Utils.log("ScreenRecorder: init - init_native returned: " + !is_error);
			}
			is_initialized = !is_error;
			Utils.log("ScreenRecorder: init - is_initialized: " + is_initialized);
			
			Hashtable<Object,Object> event = Utils.newEvent(SCREENRECORDER);
			event.put(EVENT_PHASE, EVENT_INIT);
			event.put(EVENT_IS_ERROR, is_error);
			if (is_error) {
				event.put(EVENT_ERROR_MESSAGE, error_message);
			}
			Utils.dispatchEvent(lua_listener, lua_script_instance, event, is_error);
		} else {
			Utils.log("ScreenRecorder: init - Initializing CircularEncoder with duration: " + duration);
			if (duration < iframe * 2) {
				Hashtable<Object,Object> event = Utils.newEvent(SCREENRECORDER);
				event.put(EVENT_PHASE, EVENT_INIT);
				event.put(EVENT_IS_ERROR, true);
				event.put(EVENT_ERROR_MESSAGE, "CircularEncoder: requested time span is too short: " + duration + " vs. " + (iframe * 2) + ".");
				Utils.dispatchEvent(lua_listener, lua_script_instance, event, true);
			} else {
				final ScreenRecorder lua_loader = this;
				activity.runOnUiThread(new Runnable() {
					@Override
					public void run() {
						is_circular_encoder_initializing = true;
						try {
							Utils.log("ScreenRecorder: init - Creating CircularEncoder with output file: " + outputFilename);
							circular_encoder = new CircularEncoder(width, height, bitrate, fps, iframe, duration, outputFilename, new EncoderHandler(lua_loader));
							Utils.log("ScreenRecorder: init - CircularEncoder created successfully");
						} catch (IOException e) {
							circular_encoder_exception = e.toString();
							Utils.log("ScreenRecorder: init - CircularEncoder creation failed: " + e.toString());
						}
					}
				});
			}
		}

		return 0;
	}

	private void circular_encoder_init_complete() {
		if (circular_encoder == null && circular_encoder_exception == null) {
			return;
		}
		is_circular_encoder_initializing = false;
		String error_message = "";
		boolean is_error = false;
		if (circular_encoder_exception != null) {
			is_error = true;
			error_message = "Failed to initialize circular encoder: " + circular_encoder_exception;
		}
		if (!is_error) {
			is_error = !init_native(width, height, render_target.pointer, x_scale, y_scale);
		}
		is_initialized = !is_error;
		Hashtable<Object, Object> event = Utils.newEvent(SCREENRECORDER);
		event.put(EVENT_PHASE, EVENT_INIT);
		event.put(EVENT_IS_ERROR, is_error);
		if (is_error) {
			event.put(EVENT_ERROR_MESSAGE, error_message);
		}
		Utils.dispatchEvent(lua_listener, lua_script_instance, event, is_error);
	}

	private int start(long L) {
		Utils.log("ScreenRecorder: start called");
		Utils.checkArgCount(L, 0);
		if (!check_is_initialized()) return 0;

		is_recording_boolean = true;
		if (use_media_recorder) {
			try {
				Utils.log("ScreenRecorder: start - Starting MediaRecorder");
				media_recorder.start();
				Utils.log("ScreenRecorder: start - MediaRecorder started successfully");
			} catch (RuntimeException e) {
				is_recording_boolean = false;
				Hashtable<Object,Object> event = Utils.newEvent(SCREENRECORDER);
				event.put(EVENT_PHASE, EVENT_RECORDED);
				event.put(EVENT_IS_ERROR, true);
				event.put(EVENT_ERROR_MESSAGE, "Failed to start media recorder: " + e.toString());
				Utils.dispatchEvent(lua_listener, lua_script_instance, event);
				return 0;
			}
		} else {
			Utils.log("ScreenRecorder: start - Starting CircularEncoder");
			circular_encoder.start();
		}
		start_native();

		return 0;
	}

	private int stop(long L) {
		Utils.log("ScreenRecorder: stop called");
		Utils.checkArgCount(L, 0);

		if (!check_is_initialized()) return 0;

		is_recording_boolean = false;
		if (use_media_recorder) {
			Utils.log("ScreenRecorder: stop - Using MediaRecorder mode");
			boolean isError = false;
			String errorMessage = null;
			try {
				Utils.log("ScreenRecorder: stop - Stopping MediaRecorder");
				media_recorder.stop();
				Utils.log("ScreenRecorder: MediaRecorder stopped successfully");
				Utils.log("ScreenRecorder: Video should be saved to: " + current_output_filename);
				
				File videoFile = new File(current_output_filename);
				Utils.log("ScreenRecorder: Video file exists? " + videoFile.exists());
				if (videoFile.exists()) {
					Utils.log("ScreenRecorder: Video file size: " + videoFile.length() + " bytes");
				}
			} catch (RuntimeException e) {
				isError = true;
				errorMessage = "Failed to stop media recorder: " + e.toString();
				Utils.log("ScreenRecorder: Error stopping MediaRecorder: " + e.toString());
			}
			media_recorder.release();
			media_recorder = null;
			
			Utils.log("ScreenRecorder: stop - Creating event table");
			Hashtable<Object,Object> event = Utils.newEvent(SCREENRECORDER);
			event.put(EVENT_PHASE, EVENT_RECORDED);
			event.put(EVENT_IS_ERROR, isError);
			if (isError) {
				event.put(EVENT_ERROR_MESSAGE, errorMessage);
			} else {
				Utils.log("ScreenRecorder: stop - Setting event.path to: " + current_output_filename);
				event.put(EVENT_PATH, current_output_filename);
			}
			
			Utils.log("ScreenRecorder: About to dispatch MediaRecorder event with path: " + (isError ? "ERROR" : current_output_filename));
			Utils.log("ScreenRecorder: Event table contents - phase: " + event.get(EVENT_PHASE) + 
				", is_error: " + event.get(EVENT_IS_ERROR) + 
				", path: " + event.get(EVENT_PATH));
			
			Utils.dispatchEvent(lua_listener, lua_script_instance, event);
		} else {
			Utils.log("ScreenRecorder: stop - Using CircularEncoder mode");
			circular_encoder.save_video();
		}
		is_initialized = false;
		is_circular_encoder_initializing = false;
		circular_encoder_exception = null;
		stop_native();

		return 0;
	}

	private int mux_audio_video(long L) {
		Utils.checkArgCount(L, 1);

		Scheme scheme = new Scheme()
				.string("audio_filename")
				.string("video_filename")
				.string("filename");

		Table params = new Table(L, 1).parse(scheme);
		final String audio_filename = params.getStringNotNull("audio_filename");
		final String video_filename = params.getStringNotNull("video_filename");
		final String filename = params.getStringNotNull("filename");

		final ScreenRecorder lua_loader = this;
		activity.runOnUiThread(new Runnable() {
			@Override
			public void run() {
				new MuxerTask(lua_loader).executeOnExecutor(AsyncTask.THREAD_POOL_EXECUTOR, audio_filename, video_filename, filename);
			}
		});
		return 0;
	}

	private void on_video_saved(boolean is_error) {
		Utils.log("ScreenRecorder: on_video_saved called with is_error: " + is_error);
		Utils.log("ScreenRecorder: current_output_filename is: " + current_output_filename);
		
		if (circular_encoder != null) {
			circular_encoder.shutdown();
			circular_encoder = null;
		}
		
		Utils.log("ScreenRecorder: on_video_saved - Creating event table");
		Hashtable<Object,Object> event = Utils.newEvent(SCREENRECORDER);
		event.put(EVENT_PHASE, EVENT_RECORDED);
		event.put(EVENT_IS_ERROR, is_error);
		if (is_error) {
			event.put(EVENT_ERROR_MESSAGE, "Failed to save the recording.");
		} else {
			Utils.log("ScreenRecorder: on_video_saved - Setting event.path to: " + current_output_filename);
			event.put(EVENT_PATH, current_output_filename);
		}
		
		Utils.log("ScreenRecorder: About to dispatch event with path: " + (is_error ? "ERROR" : current_output_filename));
		Utils.log("ScreenRecorder: Event table contents - phase: " + event.get(EVENT_PHASE) + 
			", is_error: " + event.get(EVENT_IS_ERROR) + 
			", path: " + event.get(EVENT_PATH));
		
		Utils.dispatchEvent(lua_listener, lua_script_instance, event);
	}

	public void on_audio_video_muxed(String error_message) {
		Hashtable<Object,Object> event = Utils.newEvent(SCREENRECORDER);
		event.put(EVENT_PHASE, EVENT_MUXED);
		event.put(EVENT_IS_ERROR, error_message != null);
		if (error_message != null) {
			event.put(EVENT_ERROR_MESSAGE, error_message);
		}
		Utils.dispatchEvent(lua_listener, lua_script_instance, event);
	}

	private static class EncoderHandler extends Handler implements CircularEncoder.Callback {
		private static final int MSG_VIDEO_SAVED = 2;
		private static final int MSG_BUFFER_STATUS = 3;
		private ScreenRecorder lua_loader;

		EncoderHandler(ScreenRecorder lua_loader) {
			this.lua_loader = lua_loader;
		}

		@Override
		public void on_video_saved(int status) {
			sendMessage(obtainMessage(MSG_VIDEO_SAVED, status, 0, null));
		}

		@Override
		public void handleMessage(Message msg) {
			if (msg.what == MSG_VIDEO_SAVED) {
				lua_loader.on_video_saved(msg.arg1 != 0);
			}
		}
	}
}
