import sys
from PIL import Image, ImageDraw
# sheet.py PNG OUT x,y,r[,label] ...  (SVG coords; png at 2x) -> 3-wide contact sheet, 300px cells
im=Image.open(sys.argv[1]); specs=sys.argv[3:]; C=300
o=Image.new('RGB',(C*3,C*((len(specs)+2)//3)),'white'); d=ImageDraw.Draw(o)
for k,sp in enumerate(specs):
    p=sp.split(','); x,y,r=float(p[0]),float(p[1]),float(p[2]); lab=p[3] if len(p)>3 else ''
    c=im.crop((int((x-r)*2),int((y-r)*2),int((x+r)*2),int((y+r)*2))).resize((C,C))
    o.paste(c,((k%3)*C,(k//3)*C)); d.text(((k%3)*C+4,(k//3)*C+4),lab,fill='red')
o.save(sys.argv[2])
