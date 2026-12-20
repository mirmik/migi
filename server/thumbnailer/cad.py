"""Convert one CAD shape to a temporary binary glTF for the local viewer."""

import sys

from OCP.BRepMesh import BRepMesh_IncrementalMesh
from OCP.IFSelect import IFSelect_RetDone
from OCP.IGESControl import IGESControl_Reader
from OCP.Message import Message_ProgressRange
from OCP.RWGltf import RWGltf_CafWriter
from OCP.STEPControl import STEPControl_Reader
from OCP.StlAPI import StlAPI_Reader
from OCP.TColStd import TColStd_IndexedDataMapOfStringString
from OCP.TCollection import TCollection_AsciiString, TCollection_ExtendedString
from OCP.TDocStd import TDocStd_Document
from OCP.TopoDS import TopoDS_Shape
from OCP.XCAFDoc import XCAFDoc_DocumentTool


def convert(kind, source, target):
    if kind == 'STL':
        shape = TopoDS_Shape()
        if not StlAPI_Reader().Read(shape, source):
            return False
    else:
        reader = STEPControl_Reader() if kind == 'STEP' else IGESControl_Reader()
        if reader.ReadFile(source) != IFSelect_RetDone or not reader.TransferRoots():
            return False
        shape = reader.OneShape()
    if shape.IsNull() or not BRepMesh_IncrementalMesh(shape, 0.01, True, 0.4).IsDone():
        return False
    doc = TDocStd_Document(TCollection_ExtendedString('BinXCAF'))
    XCAFDoc_DocumentTool.ShapeTool_s(doc.Main()).AddShape(shape, False)
    writer = RWGltf_CafWriter(TCollection_AsciiString(target), True)
    return writer.Perform(doc, TColStd_IndexedDataMapOfStringString(), Message_ProgressRange())


if __name__ == '__main__':
    sys.exit(0 if convert(*sys.argv[1:]) else 1)
