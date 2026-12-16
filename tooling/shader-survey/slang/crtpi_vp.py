import sys, json
sys.path.insert(0, "/home/claude/wt-320/tooling/shader-survey")
import render, gles
print(gles.context(3, 0)[0], file=sys.stderr)
frame = render.test_frame()
for vp in [(1440,1080),(1920,1080),(2400,1080)]:
    for rel in sys.argv[2:]:
        r = []
        for k in range(3):
            img, times, err, sizes = render.run(sys.argv[1], rel, frame, vp); r += times[1:]
        r = sorted(r)[:4]
        print(rel, vp, 'ms', round(1000*sum(r)/len(r), 1))
