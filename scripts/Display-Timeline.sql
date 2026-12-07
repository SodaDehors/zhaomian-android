-- Perfetto Trace Processor. Resolve the overlay draw by ancestry, then join
-- Window and SurfaceFlinger by their respective FrameTimeline tokens.
WITH capture_labels AS (
    SELECT substr(c.name, 12) AS label, c.ts, t.upid
    FROM slice c
    JOIN slice analysis ON analysis.id = c.parent_id AND analysis.track_id = c.track_id
    JOIN thread_track tt ON tt.id = c.track_id
    JOIN thread t ON t.utid = tt.utid
    WHERE c.name GLOB 'zm.capture.*.c[0-9]*.t[0-9]*.r[01]'
      AND c.dur >= 0 AND analysis.dur > 0
      AND analysis.name = 'zm.frame.' || substr(c.name, 12, instr(substr(c.name, 12), '.c') - 1)
),
captures AS (
    SELECT
        substr(label, 1, instr(label, '.c') - 1) AS frame_key,
        ts AS recorded_ns,
        upid,
        CAST(substr(label, instr(label, '.c') + 2, instr(label, '.t') - instr(label, '.c') - 2) AS INT) AS callback_ns,
        CAST(substr(label, instr(label, '.t') + 2, instr(label, '.r') - instr(label, '.t') - 2) AS INT) AS image_ns,
        CAST(substr(label, instr(label, '.r') + 2) AS INT) AS realtime
    FROM capture_labels
),
draws AS (
    SELECT
        substr(d.name, 9) AS frame_key,
        d.track_id,
        d.ts AS draw_ns,
        d.ts + d.dur AS draw_end_ns,
        p.upid,
        CAST(substr(a.name, length('Choreographer#doFrame ') + 1) AS INT) AS surface_token
    FROM slice d
    JOIN ancestor_slice(d.id) a ON a.track_id = d.track_id
    JOIN thread_track tt ON tt.id = d.track_id
    JOIN thread t ON t.utid = tt.utid
    JOIN process p ON p.upid = t.upid
    WHERE d.name GLOB 'zm.draw.*'
      AND d.dur >= 0
      AND a.name GLOB 'Choreographer#doFrame [0-9]*'
      AND a.dur > 0
      AND d.ts + d.dur <= a.ts + a.dur
      AND p.name = 'com.zhaomian.oslab'
      AND t.tid = p.pid
),
ordered AS (
    SELECT
        c.frame_key, c.callback_ns, c.image_ns, c.realtime,
        d.draw_ns, d.surface_token, surface.display_frame_token AS display_token,
        screen.ts + screen.dur AS present_ns, screen.present_type,
        row_number() OVER (
            PARTITION BY c.frame_key
            ORDER BY screen.ts + screen.dur, d.draw_ns
        ) AS display_order
    FROM captures c
    JOIN draws d ON d.frame_key = c.frame_key AND d.upid = c.upid
    JOIN slice ui ON ui.name = 'zm.ui.' || c.frame_key AND ui.track_id = d.track_id
    JOIN actual_frame_timeline_slice surface
      ON surface.upid = d.upid AND surface.surface_frame_token = d.surface_token
    JOIN actual_frame_timeline_slice screen
      ON screen.display_frame_token = surface.display_frame_token AND screen.surface_frame_token IS NULL
    JOIN process sf ON sf.upid = screen.upid
    WHERE ui.dur >= 0 AND 0 < c.callback_ns AND c.callback_ns <= c.recorded_ns
      AND c.recorded_ns <= ui.ts AND ui.ts + ui.dur <= d.draw_ns
      AND surface.layer_name GLOB '*com.zhaomian.oslab*MainActivity*'
      AND sf.name IN ('/system/bin/surfaceflinger', 'surfaceflinger')
      AND surface.dur > 0 AND screen.dur > 0
      AND d.draw_end_ns <= screen.ts + screen.dur
      AND surface.present_type IN ('Early Present', 'On-time Present', 'Late Present')
      AND screen.present_type IN ('Early Present', 'On-time Present', 'Late Present')
)
SELECT
    frame_key, callback_ns, image_ns, realtime, draw_ns, surface_token, display_token, present_ns, present_type,
    (SELECT count(*) FROM stats WHERE severity IN ('error', 'data_loss') AND value > 0) AS trace_errors,
    (SELECT coalesce(sum(value), 0) FROM stats WHERE name = 'ftrace_setup_errors') AS ftrace_setup_errors
FROM ordered
WHERE display_order = 1
ORDER BY callback_ns;
