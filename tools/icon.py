# python + Pillow, only needed to regenerate the Windows app icon.
from PIL import Image, ImageDraw
size = 1024
im = Image.new('RGBA',(size,size))
draw = ImageDraw.Draw(im)
draw.rounded_rectangle((8,8,1016,1016),radius=253,fill='#275AEC')
for flip, color in [(False, 'white'), (True, '#8EF3D5')]:
    pts=[(209,306),(594,306),(594,200),(848,389),(594,573),(594,462),(209,462)]
    if flip: pts=[(1024-x,1024-y) for x,y in pts]
    draw.polygon(pts,fill=color)
im.save('src/Assets/app.ico',sizes=[(n,n) for n in (16,20,24,32,40,48,64,128,256)])
im.resize((144,144),Image.Resampling.LANCZOS).save('src/Assets/logo.png')
