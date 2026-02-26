/*
 * Copyright 2014 Google Inc. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package extension.screenrecorder;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.Objects;

class CircularEncoder {
	private static final String MIME_TYPE = "video/avc";
	private EncoderThread encoder_thread;
	private Surface input_surface;
	private MediaCodec encoder;
	private File output_file;

	interface Callback {
		void on_video_saved(int status);
	}

	CircularEncoder(int width, int height, int bitrate, int framerate, int iframe, int duration, String filename, Callback callback) throws IOException {
		Utils.log("CircularEncoder: Constructor called with filename: " + filename);
		CircularEncoderBuffer encoder_buffer = new CircularEncoderBuffer(bitrate, framerate, duration);

		MediaFormat format = MediaFormat.createVideoFormat(MIME_TYPE, width, height);
		format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
		format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
		format.setInteger(MediaFormat.KEY_FRAME_RATE, framerate);
		format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iframe);

		output_file = new File(filename);
		Utils.log("CircularEncoder: Output file set to: " + output_file.getAbsolutePath());
		encoder = MediaCodec.createEncoderByType(MIME_TYPE);
		encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
		input_surface = encoder.createInputSurface();
		encoder_thread = new EncoderThread(encoder, encoder_buffer, callback);
		Utils.log("CircularEncoder: Constructor completed successfully");
	}

	void start() {
		encoder.start();
		encoder_thread.start();
	}

	Surface get_input_surface() {
		return input_surface;
	}

	String get_output_filename() {
		return output_file.getAbsolutePath();
	}

	void shutdown() {
		Handler handler = encoder_thread.get_handler();
		handler.sendMessage(handler.obtainMessage(EncoderThread.EncoderHandler.MSG_SHUTDOWN));
		try {
			encoder_thread.join();
		} catch (InterruptedException ie) {
			Utils.log("Encoder thread join() was interrupted.");
		}
		if (encoder != null) {
			encoder.stop();
			encoder.release();
			encoder = null;
		}
	}

	void drain_encoder() {
		Handler handler = encoder_thread.get_handler();
		if (handler != null) {
			handler.sendMessage(handler.obtainMessage(EncoderThread.EncoderHandler.MSG_DRAIN_ENCODER));
		}
	}

	void save_video() {
		Handler handler = encoder_thread.get_handler();
		if (handler != null) {
			handler.sendMessage(handler.obtainMessage(EncoderThread.EncoderHandler.MSG_SAVE_VIDEO, output_file));
		}
	}

	private static class EncoderThread extends Thread {
		private MediaCodec encoder;
		private MediaFormat format;
		private MediaCodec.BufferInfo buffer_info;

		private EncoderHandler handler;
		private CircularEncoderBuffer encoder_buffer;
		private CircularEncoder.Callback callback;

		private volatile boolean is_ready = false;

		EncoderThread(MediaCodec encoder, CircularEncoderBuffer encoder_buffer, CircularEncoder.Callback callback) {
			this.encoder = encoder;
			this.encoder_buffer = encoder_buffer;
			this.callback = callback;
			buffer_info = new MediaCodec.BufferInfo();
			setPriority(Thread.MAX_PRIORITY);
		}

		@Override
		public void run() {
			Looper.prepare();
			handler = new EncoderHandler(this);
			is_ready = true;

			Looper.loop();

			is_ready = false;
			handler = null;
		}

		EncoderHandler get_handler() {
			if (is_ready) {
				return handler;
			} else {
				return null;
			}
		}

		void drain_encoder() {
			final int timeout_usec = 0;
			while (true) {
				int status = encoder.dequeueOutputBuffer(buffer_info, timeout_usec);
				if (status == MediaCodec.INFO_TRY_AGAIN_LATER) {
					break;
				} else if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
					format = encoder.getOutputFormat();
				} else {
					ByteBuffer encoded_data = encoder.getOutputBuffer(status);
					if (encoded_data == null) {
						Utils.log("CircularEncoder: encoder output buffer " + status + " was null.");
						break;
					}
					if ((buffer_info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
						buffer_info.size = 0;
					}
					if (buffer_info.size != 0) {
						encoded_data.position(buffer_info.offset);
						encoded_data.limit(buffer_info.offset + buffer_info.size);
						encoder_buffer.add(encoded_data, buffer_info.flags, buffer_info.presentationTimeUs);
					}
					encoder.releaseOutputBuffer(status, false);
					if ((buffer_info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
						Utils.log("CircularEncoder: reached end of stream unexpectedly.");
						break;
					}
				}
			}
		}

		void save_video(File output_file) {
			Utils.log("CircularEncoder: save_video called with output_file: " + output_file.getAbsolutePath());
			int index = encoder_buffer.get_first_index();
			if (index < 0) {
				Utils.log("CircularEncoder: Unable to get first index.");
				callback.on_video_saved(1);
				return;
			}
			MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
			MediaMuxer muxer = null;
			int result;
			try {
				Utils.log("CircularEncoder: Creating MediaMuxer for: " + output_file.getPath());
				muxer = new MediaMuxer(output_file.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
				if (format == null) {
					Utils.log("CircularEncoder: Output format is null. No video data received yet.");
					result = 3;
				} else {
					int videoTrack = muxer.addTrack(format);
					muxer.start();
					do {
						ByteBuffer buf = encoder_buffer.get_chunk(index, info);
						muxer.writeSampleData(videoTrack, buf, info);
						index = encoder_buffer.get_next_index(index);
					} while (index >= 0);
					result = 0;
					Utils.log("CircularEncoder: Video saved successfully to: " + output_file.getAbsolutePath());
				}
			} catch (IOException ioe) {
				Utils.log("CircularEncoder: Muxer failed: " + ioe.toString());
				result = 2;
			} catch (Exception e) {
				Utils.log("CircularEncoder: Unexpected error: " + e.toString());
				result = 4;
			} finally {
				if (muxer != null) {
					try {
						muxer.stop();
						muxer.release();
					} catch (IllegalStateException e) {
						Utils.log("CircularEncoder: Muxer stop failed: " + e.toString());
					}
				}
			}
			Utils.log("CircularEncoder: Calling on_video_saved with result: " + result);
			callback.on_video_saved(result);
		}

		private static class EncoderHandler extends Handler {
			private static final int MSG_DRAIN_ENCODER = 1;
			private static final int MSG_SAVE_VIDEO = 2;
			private static final int MSG_SHUTDOWN = 3;

			private WeakReference<EncoderThread> weak_encoder_thread;

			EncoderHandler(EncoderThread encoder_thread) {
				weak_encoder_thread = new WeakReference<EncoderThread>(encoder_thread);
			}

			@Override
			public void handleMessage(Message msg) {
				EncoderThread encoder_thread = weak_encoder_thread.get();
				if (encoder_thread == null) {
					Utils.log("EncoderHandler.handleMessage: weak ref is null");
					return;
				}

				switch (msg.what) {
					case MSG_DRAIN_ENCODER:
						encoder_thread.drain_encoder();
						break;
					case MSG_SAVE_VIDEO:
						encoder_thread.save_video((File)msg.obj);
						break;
					case MSG_SHUTDOWN:
						Objects.requireNonNull(Looper.myLooper()).quit();
						break;
					default:
						throw new RuntimeException("unknown message " + msg.what);
				}
			}
		}
	}
}
