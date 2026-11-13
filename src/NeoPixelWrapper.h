#ifndef NEOPIXELWRAPPER_H
#define NEOPIXELWRAPPER_H
#include <new>
#include <NeoPixelAnimator.h>
#include <NeoPixelBus.h>
//https://github.com/Makuna/NeoPixelBus/issues/103


#if defined(ESP8266)
#define NP_METHOD NeoEsp8266Uart1800KbpsMethod
#elif defined(ESP32)
#define NP_METHOD NeoEsp32Rmt0800KbpsMethod
#else
#error "Unsupported board class"
#endif

enum NeoPixelType
{
  NeoPixelType_Rgb  = 0,
  NeoPixelType_Grb  = 1,
  NeoPixelType_Rbg  = 2,
  NeoPixelType_Rgbw = 3,
  NeoPixelType_Grbw = 4,
  NeoPixelType_Brg = 5,
  NeoPixelType_Bgr = 6
};

class NeoPixelWrapper
{
public:
  NeoPixelWrapper() :
      // initialize each member to null
      _type(NeoPixelType_Rgb),
      _pRgb(NULL),
      _pBrg(NULL),
      _pBgr(NULL),
      _pGrb(NULL),
      _pRbg(NULL),
      _pRgbw(NULL),
      _pGrbw(NULL)
  {

  }

  ~NeoPixelWrapper()
  {
    cleanup();
  }

  // Creates the driver for the given color order. Returns false when its pixel buffer could not be
  // allocated: NeoPixelBus does not check its malloc() and Begin() would clear the buffer through
  // a null pointer, so the buffer is checked between the constructor and Begin(). An unknown type
  // creates no driver (the strip stays dark) and is not a failure.
  bool Begin(uint16_t type, uint16_t countPixels, uint8_t pin)
  {
    cleanup();
    _type = (NeoPixelType)type;

    bool ok = true;
    switch (_type) {
      case NeoPixelType_Rgb:  ok = start(_pRgb,  countPixels, pin, "RGB");  break;
      case NeoPixelType_Brg:  ok = start(_pBrg,  countPixels, pin, "BRG");  break;
      case NeoPixelType_Bgr:  ok = start(_pBgr,  countPixels, pin, "BGR");  break;
      case NeoPixelType_Grb:  ok = start(_pGrb,  countPixels, pin, "GRB");  break;
      case NeoPixelType_Rbg:  ok = start(_pRbg,  countPixels, pin, "RBG");  break;
      case NeoPixelType_Rgbw: ok = start(_pRgbw, countPixels, pin, "RGBW"); break;
      case NeoPixelType_Grbw: ok = start(_pGrbw, countPixels, pin, "GRBW"); break;
    }
    // without a driver Show() and SetPixelColor() must not dereference the null pointer of the type
    if (!ok) _type = NoDriver;
    return ok;
  }

  void Show()
  {
    switch (_type) {
      case NeoPixelType_Rgb:  _pRgb->Show();   break;
      case NeoPixelType_Brg:  _pBrg->Show();   break;
      case NeoPixelType_Bgr:  _pBgr->Show();   break;
      case NeoPixelType_Grb:  _pGrb->Show();   break;
      case NeoPixelType_Rbg:  _pRbg->Show();   break;
      case NeoPixelType_Rgbw: _pRgbw->Show();  break;
      case NeoPixelType_Grbw: _pGrbw->Show();  break;
    }
  }

  bool CanShow() const
  {
    switch (_type) {
      case NeoPixelType_Rgb:  return _pRgb->CanShow();
      case NeoPixelType_Brg:  return _pBrg->CanShow();
      case NeoPixelType_Bgr:  return _pBgr->CanShow();
      case NeoPixelType_Grb:  return _pGrb->CanShow();
      case NeoPixelType_Rbg:  return _pRbg->CanShow();
      case NeoPixelType_Rgbw: return _pRgbw->CanShow();
      case NeoPixelType_Grbw: return _pGrbw->CanShow();
      default: return false;
    }
  }

    void SetPixelColor(uint16_t indexPixel, RgbColor color)
    {
      switch (_type) {
        case NeoPixelType_Rgb: _pRgb->SetPixelColor(indexPixel, color);   break;
        case NeoPixelType_Brg: _pBrg->SetPixelColor(indexPixel, color);   break;
        case NeoPixelType_Bgr: _pBgr->SetPixelColor(indexPixel, color);   break;
        case NeoPixelType_Grb: _pGrb->SetPixelColor(indexPixel, color);   break;
        case NeoPixelType_Rbg: _pRbg->SetPixelColor(indexPixel, color);   break;
        case NeoPixelType_Rgbw:_pRgbw->SetPixelColor(indexPixel, color);  break;
        case NeoPixelType_Grbw:_pGrbw->SetPixelColor(indexPixel, color);  break;
      }
    }

    void SetPixelColor(uint16_t indexPixel, HslColor color)
    {
      //implement if needed
    }

    void SetPixelColor(uint16_t indexPixel, RgbwColor color)
    {
      //implement if needed
    }

    RgbColor GetPixelColor(uint16_t indexPixel) const
    {
      return 0;//implement if needed
    }

    void ClearTo(RgbColor color)
    {
    }

    void ClearTo(RgbwColor color)
    {
    }

    void ClearTo(RgbColor color, uint16_t first, uint16_t last)
    {
    }

    void ClearTo(RgbwColor color, uint16_t first, uint16_t last)
    {
    }

    void RotateLeft(uint16_t rotationCount)
    {
    }

    void RotateLeft(uint16_t rotationCount, uint16_t first, uint16_t last)
    {
    }

    void ShiftLeft(uint16_t shiftCount)
    {
    }

    void ShiftLeft(uint16_t shiftCount, uint16_t first, uint16_t last)
    {
    }

    void RotateRight(uint16_t rotationCount)
    {
    }

    void RotateRight(uint16_t rotationCount, uint16_t first, uint16_t last)
    {
    }

    void ShiftRight(uint16_t shiftCount)
    {
    }

    void ShiftRight(uint16_t shiftCount, uint16_t first, uint16_t last)
    {
    }

private:
  NeoPixelType _type;

  // have a member for every possible type
  NeoPixelBus<NeoRgbFeature,NP_METHOD>*  _pRgb;
  NeoPixelBus<NeoBrgFeature,NP_METHOD>*  _pBrg;
  NeoPixelBus<NeoBgrFeature,NP_METHOD>*  _pBgr;
  NeoPixelBus<NeoGrbFeature,NP_METHOD>*  _pGrb;
  NeoPixelBus<NeoRbgFeature,NP_METHOD>*  _pRbg;
  NeoPixelBus<NeoRgbwFeature,NP_METHOD>* _pRgbw;
  NeoPixelBus<NeoGrbwFeature,NP_METHOD>* _pGrbw;

  // a type no switch handles (within the value range of the enum): no driver, its buffer could not be allocated
  static constexpr NeoPixelType NoDriver = (NeoPixelType)7;

  template<typename T_BUS> static bool start(T_BUS*& bus, uint16_t countPixels, uint8_t pin, const char* name)
  {
    bus = new (std::nothrow) T_BUS(countPixels, pin);
    if (bus == NULL || bus->Pixels() == NULL) {
      delete bus;
      bus = NULL;
      Serial.printf("Not enough memory for the %s driver of %u LEDs\n", name, countPixels);
      return false;
    }
    bus->Begin();
    Serial.println(name);
    return true;
  }

  void cleanup()
  {
    switch (_type) {
      case NeoPixelType_Rgb:  delete _pRgb ; _pRgb  = NULL; break;
      case NeoPixelType_Brg:  delete _pBrg ; _pBrg  = NULL; break;
      case NeoPixelType_Bgr:  delete _pBgr ; _pBgr  = NULL; break;
      case NeoPixelType_Grb:  delete _pGrb ; _pGrb  = NULL; break;
      case NeoPixelType_Rbg:  delete _pRbg ; _pRbg  = NULL; break;
      case NeoPixelType_Rgbw: delete _pRgbw; _pRgbw = NULL; break;
      case NeoPixelType_Grbw: delete _pGrbw; _pGrbw = NULL; break;
    }
  }
};

#endif
