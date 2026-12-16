import os
import sys
import shutil

def main():
    script_dir = os.path.dirname(os.path.abspath(__file__))
    dest_dir = os.path.abspath(os.path.join(script_dir, "..", "src", "main", "resources"))
    dest_file = os.path.join(dest_dir, "yolo11s-pose.onnx")
    
    if os.path.exists(dest_file):
        print(f"Model already exists at {dest_file}")
        return

    # Try to import ultralytics, install if missing
    try:
        from ultralytics import YOLO
    except ImportError:
        print("ultralytics package not found. Installing via pip...")
        import subprocess
        subprocess.check_call([sys.executable, "-m", "pip", "install", "ultralytics", "onnx"])
        from ultralytics import YOLO

    import onnx

    print("Downloading and exporting YOLO11s-pose model to ONNX...")
    model = YOLO("yolo11s-pose.pt")
    # Export with standard 640x640 input shape, opset 19, IR <= 10 (self-contained)
    path = model.export(format="onnx", opset=19, imgsz=640, dynamic=False, simplify=False)
    
    if os.path.exists(path):
        os.makedirs(dest_dir, exist_ok=True)
        m = onnx.load(path, load_external_data=True)
        if m.ir_version > 10:
            m.ir_version = 10
        onnx.save_model(m, dest_file, save_as_external_data=False)
        if os.path.abspath(path) != os.path.abspath(dest_file) and os.path.exists(path):
            os.remove(path)
        print(f"Successfully exported and moved model to {dest_file}")
        
        # Clean up temporary downloads
        if os.path.exists("yolo11s-pose.pt"):
            os.remove("yolo11s-pose.pt")
    else:
        print("Failed to export model to ONNX.")

if __name__ == "__main__":
    main()
