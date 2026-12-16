"""Verify the production Kotlin estimator using a test-only desktop OpenCV bridge.

Only OpenCV API calls are adapted; marker selection and gating run from actual Kotlin source.
Generated adapters live under build/, are not Android sources, and never enter the application.
"""
from pathlib import Path
import os
import subprocess
import sys


def serve():
    import cv2
    import numpy as np
    for line in sys.stdin:
        try:
            parts = line.strip().split("|")
            op = parts[0]
            a = [np.array([float(v) for v in x.split(",") if v], dtype=np.float64) for x in parts[1:]]
            if op == "rot":
                result = cv2.Rodrigues(a[0].reshape(3, 3) if a[0].size == 9 else a[0].reshape(3, 1))[0].ravel()
            elif op == "project":
                result = cv2.projectPoints(a[0].reshape(-1, 3), a[1], a[2], a[3].reshape(3, 3), a[4])[0].ravel()
            else:
                obj, img, k, dist, rv, tv, opts = a
                if op == "ransac":
                    ok, rv, tv, _ = cv2.solvePnPRansac(obj.reshape(-1, 3), img.reshape(-1, 2), k.reshape(3, 3), dist,
                        iterationsCount=100, reprojectionError=float(opts[1]), confidence=0.99, flags=cv2.SOLVEPNP_ITERATIVE)
                else:
                    guess = bool(opts[0])
                    ok, rv, tv = cv2.solvePnP(obj.reshape(-1, 3), img.reshape(-1, 2), k.reshape(3, 3), dist,
                        rv.reshape(3, 1) if guess else None, tv.reshape(3, 1) if guess else None,
                        useExtrinsicGuess=guess, flags=cv2.SOLVEPNP_ITERATIVE)
                result = np.concatenate(([1.0], rv.ravel(), tv.ravel())) if ok else np.array([0.0])
            print("OK " + " ".join(str(float(x)) for x in result), flush=True)
        except Exception as exc:
            print("ERR " + str(exc).replace("\n", " "), flush=True)


def verify():
    root = Path(__file__).resolve().parents[3]
    out = root / "build/verification/legacy-adaptive/pose-bridge"
    classes = out / "classes"
    classes.mkdir(parents=True, exist_ok=True)
    cache = Path(r"C:\Users\cj-la\.gradle\caches\modules-2\files-2.1")
    jdk = Path(r"D:\Androidstudio\jbr\bin")

    def jar(group, artifact, version):
        return next((cache / group / artifact / version).rglob(f"{artifact}-{version}.jar"))

    std = jar("org.jetbrains.kotlin", "kotlin-stdlib", "2.1.0")
    ann = jar("org.jetbrains", "annotations", "13.0")
    junit = jar("junit", "junit", "4.13.2")
    hamcrest = jar("org.hamcrest", "hamcrest-core", "1.3")
    compiler = [std, ann,
        jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable", "2.1.0"),
        jar("org.jetbrains.kotlin", "kotlin-script-runtime", "2.1.0"),
        jar("org.jetbrains.kotlin", "kotlin-daemon-embeddable", "2.1.0"),
        jar("org.jetbrains.intellij.deps", "trove4j", "1.0.20200330"),
        jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.9.0")]
    adapters = {
      "core/Point.java": 'package org.opencv.core; public class Point { public double x,y; public Point(double a,double b){x=a;y=b;} }',
      "core/Point3.java": 'package org.opencv.core; public class Point3 { public double x,y,z; public Point3(double a,double b,double c){x=a;y=b;z=c;} }',
      "core/CvType.java": 'package org.opencv.core; public class CvType { public static final int CV_64F=6; }',
      "core/Mat.java": '''package org.opencv.core; public class Mat {
        public double[] data=new double[0]; public int rows=0,cols=0;
        public Mat(){} public Mat(int r,int c,int type){set(new double[r*c],r,c);}
        public void set(double[] a,int r,int c){data=a.clone();rows=r;cols=c;}
        public int put(int r,int c,double... a){System.arraycopy(a,0,data,r*cols+c,a.length);return a.length;}
        public double[] get(int r,int c){return new double[]{data[r*cols+c]};}
        public void release(){} }''',
      "core/MatOfDouble.java": '''package org.opencv.core; public class MatOfDouble extends Mat {
        public MatOfDouble(double... a){set(a,a.length,1);} }''',
      "core/MatOfPoint2f.java": '''package org.opencv.core; import java.util.*; public class MatOfPoint2f extends Mat {
        public void fromList(List<Point> p){double[] a=new double[p.size()*2];for(int i=0;i<p.size();i++){a[2*i]=p.get(i).x;a[2*i+1]=p.get(i).y;}set(a,p.size(),2);}
        public Point[] toArray(){Point[] p=new Point[data.length/2];for(int i=0;i<p.length;i++)p[i]=new Point(data[2*i],data[2*i+1]);return p;} }''',
      "core/MatOfPoint3f.java": '''package org.opencv.core; import java.util.*; public class MatOfPoint3f extends Mat {
        public void fromList(List<Point3> p){double[] a=new double[p.size()*3];for(int i=0;i<p.size();i++){a[3*i]=p.get(i).x;a[3*i+1]=p.get(i).y;a[3*i+2]=p.get(i).z;}set(a,p.size(),3);}
        public Point3[] toArray(){Point3[] p=new Point3[data.length/3];for(int i=0;i<p.length;i++)p[i]=new Point3(data[3*i],data[3*i+1],data[3*i+2]);return p;} }''',
      "calib3d/Calib3d.java": '''package org.opencv.calib3d;
        import org.opencv.core.*; import java.io.*; import java.util.*;
        public class Calib3d {
          public static final int SOLVEPNP_ITERATIVE=0;
          private static Process process; private static BufferedReader reader; private static PrintWriter writer;
          private static synchronized double[] call(String op,double[]... arrays){try{
            if(process==null){process=new ProcessBuilder(System.getenv("LEGACY_CV_PYTHON"),System.getenv("LEGACY_CV_SCRIPT"),"--server").redirectError(ProcessBuilder.Redirect.INHERIT).start();
              reader=new BufferedReader(new InputStreamReader(process.getInputStream()));writer=new PrintWriter(process.getOutputStream(),true);
              Runtime.getRuntime().addShutdownHook(new Thread(()->process.destroy()));}
            StringBuilder s=new StringBuilder(op);for(double[] a:arrays){s.append('|');for(double v:a)s.append(v).append(',');}writer.println(s.toString());
            String answer=reader.readLine();if(answer==null||!answer.startsWith("OK "))throw new RuntimeException(answer);
            return Arrays.stream(answer.substring(3).trim().split(" +")).mapToDouble(Double::parseDouble).toArray();
          }catch(IOException e){throw new RuntimeException(e);}}
          public static boolean solvePnP(MatOfPoint3f o,MatOfPoint2f i,Mat k,MatOfDouble d,Mat r,Mat t,boolean guess,int flags){
            double[] a=call("solve",o.data,i.data,k.data,d.data,r.data,t.data,new double[]{guess?1:0,flags});return pose(a,r,t);}
          public static boolean solvePnPRansac(MatOfPoint3f o,MatOfPoint2f i,Mat k,MatOfDouble d,Mat r,Mat t,boolean guess,int n,float error,double conf,Mat inliers,int flags){
            double[] a=call("ransac",o.data,i.data,k.data,d.data,r.data,t.data,new double[]{guess?1:0,error});return pose(a,r,t);}
          private static boolean pose(double[] a,Mat r,Mat t){if(a[0]==0)return false;r.set(Arrays.copyOfRange(a,1,4),3,1);t.set(Arrays.copyOfRange(a,4,7),3,1);return true;}
          public static void Rodrigues(Mat a,Mat b){double[] r=call("rot",a.data);b.set(r,3,r.length==9?3:1);}
          public static void projectPoints(MatOfPoint3f o,Mat r,Mat t,Mat k,MatOfDouble d,MatOfPoint2f p){double[] a=call("project",o.data,r.data,t.data,k.data,d.data);p.set(a,a.length/2,2);}
        }''',
    }
    java_files = []
    for name, code in adapters.items():
        target = out / "src/org/opencv" / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(code, encoding="utf-8")
        java_files.append(str(target))
    subprocess.run([str(jdk / "javac.exe"), "-encoding", "UTF-8", "-d", str(classes), *java_files], check=True)
    src = root / "app/src/main/java/com/example/msdksample/DroneControl"
    names = ["LegacyBoardPoseEstimator", "LegacyMarkerLandingConfig", "DualMarkerLandingConfig", "LegacyLandingQuality",
        "LegacyHoverLandingPolicy", "LandingSafetyPolicy", "LandingVisionPolicy", "LandingDockSession", "LandingLimits"]
    cp = os.pathsep.join(str(x) for x in [classes, std, ann, junit, hamcrest])
    args = ["-no-stdlib", "-no-reflect", "-jvm-target", "1.8", "-classpath", cp, "-d", str(classes),
        *[str(src / (name + ".kt")) for name in names], str(Path(__file__).with_name("LegacyBoardPoseMathTest.kt"))]
    argfile = out / "compile.args"
    argfile.write_text("\n".join('"' + a.replace("\\", "/") + '"' for a in args), encoding="utf-8")
    subprocess.run([str(jdk / "java.exe"), "-cp", os.pathsep.join(map(str, compiler)),
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "@" + str(argfile)], check=True)
    env = dict(os.environ, LEGACY_CV_PYTHON=sys.executable, LEGACY_CV_SCRIPT=str(Path(__file__).resolve()))
    subprocess.run([str(jdk / "java.exe"), "-cp", cp, "org.junit.runner.JUnitCore",
        "com.example.msdksample.LegacyBoardPoseMathTest"], check=True, env=env)


if __name__ == "__main__":
    serve() if "--server" in sys.argv else verify()
